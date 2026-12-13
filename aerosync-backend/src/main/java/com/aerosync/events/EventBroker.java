package com.aerosync.events;

import com.aerosync.model.OperationalEvent;
import com.aerosync.repository.OperationalEventRepository;
import com.aerosync.security.AirportScope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Delivers operational events to connected clients, reading them from the
 * event table (the source of truth). Each event goes only to subscribers
 * whose airport scope intersects the event's audience. A client that
 * reconnects with the id of the last event it processed first gets every
 * event it missed (up to {@link #REPLAY_LIMIT}; beyond that it is told to
 * reload its state), so nothing is lost and nothing is delivered twice per
 * connection. Works on one backend instance; with several, each instance
 * still delivers from the shared table.
 */
@Slf4j
@Component
public class EventBroker implements EventWakeup, DisposableBean {

    public static final int REPLAY_LIMIT = 500;

    /** A connected client. */
    public static final class Subscription {
        private final String id = UUID.randomUUID().toString();
        private final AirportScope scope;
        private final EventSink sink;
        private long lastSentId;

        Subscription(AirportScope scope, EventSink sink, long lastSentId) {
            this.scope = scope;
            this.sink = sink;
            this.lastSentId = lastSentId;
        }

        public String id() {
            return id;
        }

        public AirportScope scope() {
            return scope;
        }
    }

    private final OperationalEventRepository events;
    private final Duration heartbeatInterval;
    private final Duration pollInterval;
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final Semaphore signal = new Semaphore(0);
    private final Object lock = new Object();
    private volatile long lastDispatchedId = -1;
    private volatile boolean running;
    private Thread worker;
    private long lastHeartbeat = System.nanoTime();

    public EventBroker(OperationalEventRepository events,
                       @Value("${aerosync.events.heartbeat-seconds:20}") long heartbeatSeconds,
                       @Value("${aerosync.events.poll-millis:2000}") long pollMillis) {
        this.events = events;
        this.heartbeatInterval = Duration.ofSeconds(heartbeatSeconds);
        this.pollInterval = Duration.ofMillis(pollMillis);
    }

    @EventListener(ContextRefreshedEvent.class)
    public void onStart() {
        start();
    }

    /** Starts the delivery thread (idempotent). */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        worker = new Thread(this::loop, "aerosync-event-broker");
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public void destroy() {
        running = false;
        signal.release();
        subscriptions.values().forEach(s -> s.sink.close());
        subscriptions.clear();
    }

    @Override
    public void wake() {
        signal.release();
    }

    /**
     * Registers a client. With {@code lastEventId}, events after it that the
     * client may see are sent first (replay); without it the client starts at
     * the current position and loads the persisted state over REST.
     */
    public Subscription subscribe(AirportScope scope, Long lastEventId, EventSink sink) throws IOException {
        synchronized (lock) {
            initPosition();
            // A client that already has events up to lastEventId never gets them again.
            long start = lastEventId == null ? lastDispatchedId : lastEventId;
            Subscription subscription = new Subscription(scope, sink, start);
            if (lastEventId != null && lastEventId < lastDispatchedId) {
                List<OperationalEvent> missed = events.findTop500ByIdGreaterThanOrderByIdAsc(lastEventId);
                if (missed.size() >= REPLAY_LIMIT && missed.get(missed.size() - 1).getId() < lastDispatchedId) {
                    sink.control("resync", Map.of("reason", "More than " + REPLAY_LIMIT
                            + " events were missed; reload the current state"));
                    subscription.lastSentId = lastDispatchedId;
                } else {
                    for (OperationalEvent event : missed) {
                        if (event.getId() > lastDispatchedId) {
                            break;
                        }
                        deliver(subscription, event);
                    }
                    subscription.lastSentId = lastDispatchedId;
                }
            }
            sink.control("ready", Map.of("last_event_id", subscription.lastSentId,
                    "airports", scope.isUnrestricted() ? List.of("*") : List.copyOf(scope.airports())));
            subscriptions.put(subscription.id, subscription);
            return subscription;
        }
    }

    public void unsubscribe(String subscriptionId) {
        Subscription removed = subscriptions.remove(subscriptionId);
        if (removed != null) {
            removed.sink.close();
        }
    }

    public int subscriberCount() {
        return subscriptions.size();
    }

    /** Sends new events to every subscriber allowed to see them. */
    public void dispatch() {
        synchronized (lock) {
            initPosition();
            List<OperationalEvent> batch;
            do {
                batch = events.findTop500ByIdGreaterThanOrderByIdAsc(lastDispatchedId);
                for (OperationalEvent event : batch) {
                    for (Subscription subscription : List.copyOf(subscriptions.values())) {
                        deliver(subscription, event);
                    }
                    lastDispatchedId = event.getId();
                }
            } while (batch.size() >= REPLAY_LIMIT);
        }
    }

    /** True when a subscriber with this scope may receive the event. */
    public static boolean visibleTo(AirportScope scope, Collection<String> audience) {
        if (scope.isUnrestricted()) {
            return true;
        }
        for (String airport : audience) {
            if (scope.includes(airport)) {
                return true;
            }
        }
        return false;
    }

    private void deliver(Subscription subscription, OperationalEvent event) {
        if (event.getId() <= subscription.lastSentId) {
            return;
        }
        if (visibleTo(subscription.scope, event.getAudience() == null ? Set.of() : event.getAudience())) {
            try {
                subscription.sink.send(OperationalEventDto.of(event));
            } catch (IOException | RuntimeException e) {
                log.debug("event=sse_drop subscription={} reason={}", subscription.id, e.getClass().getSimpleName());
                unsubscribe(subscription.id);
                return;
            }
        }
        subscription.lastSentId = event.getId();
    }

    private void initPosition() {
        if (lastDispatchedId < 0) {
            lastDispatchedId = events.findMaxId();
        }
    }

    void heartbeat() {
        for (Subscription subscription : List.copyOf(subscriptions.values())) {
            try {
                subscription.sink.heartbeat();
            } catch (IOException | RuntimeException e) {
                unsubscribe(subscription.id);
            }
        }
    }

    private void loop() {
        while (running) {
            try {
                signal.tryAcquire(pollInterval.toMillis(), TimeUnit.MILLISECONDS);
                signal.drainPermits();
                if (!running) {
                    break;
                }
                dispatch();
                if (System.nanoTime() - lastHeartbeat >= heartbeatInterval.toNanos()) {
                    lastHeartbeat = System.nanoTime();
                    heartbeat();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // Database briefly unavailable: try again on the next tick.
                log.warn("event=event_dispatch_failed reason={}", e.getClass().getSimpleName());
            }
        }
    }
}
