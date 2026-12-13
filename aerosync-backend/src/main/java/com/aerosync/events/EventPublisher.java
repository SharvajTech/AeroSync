package com.aerosync.events;

import com.aerosync.model.OperationalEvent;
import com.aerosync.propagation.TransactionRunner;
import com.aerosync.repository.OperationalEventRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Writes operational events in the caller's transaction (transactional
 * outbox): an event exists exactly when the change it describes was
 * committed. Delivery to connected clients reads the table afterwards.
 */
@Component
public class EventPublisher {

    private final OperationalEventRepository events;
    private final TransactionRunner transactions;
    private final EventWakeup wakeup;
    private final Clock clock;

    @Autowired
    public EventPublisher(OperationalEventRepository events, TransactionRunner transactions, EventWakeup wakeup) {
        this(events, transactions, wakeup, Clock.systemUTC());
    }

    public EventPublisher(OperationalEventRepository events, TransactionRunner transactions, EventWakeup wakeup,
                          Clock clock) {
        this.events = events;
        this.transactions = transactions;
        this.wakeup = wakeup;
        this.clock = clock;
    }

    /**
     * @param audience airports allowed to receive the event; must not be empty
     */
    public OperationalEvent publish(String type, Long disruptionId, Long proposalId, String airport, Integer hop,
                                    String actor, String summary, Map<String, Object> payload,
                                    Collection<String> audience) {
        Objects.requireNonNull(type, "type");
        Set<String> recipients = new LinkedHashSet<>(audience);
        if (recipients.isEmpty()) {
            throw new IllegalArgumentException("An event needs at least one airport in its audience");
        }
        OperationalEvent event = events.save(OperationalEvent.builder()
                .eventType(type)
                .disruptionId(disruptionId)
                .proposalId(proposalId)
                .airportCode(airport)
                .hop(hop)
                .actor(actor)
                .summary(summary.length() > 500 ? summary.substring(0, 497) + "..." : summary)
                .payload(payload == null ? new LinkedHashMap<>() : new LinkedHashMap<>(payload))
                .createdAt(Instant.now(clock))
                .audience(recipients)
                .build());
        transactions.afterCommit(wakeup::wake);
        return event;
    }
}
