package com.aerosync.events;

import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;

/**
 * Real-time operational events (Server-Sent Events).
 *
 * <p>{@code GET /api/events/stream} needs the usual {@code Authorization:
 * Bearer} header (the dashboard reads the stream with {@code fetch}, so the
 * token never appears in a URL). Optional {@code airports=BOM,BLR} narrows
 * the subscription; asking for an airport outside the user's scope is
 * refused with 403. {@code Last-Event-ID} resumes after the last processed
 * event. The stream closes after {@code aerosync.events.stream-minutes}; the
 * client reconnects, which checks the token again.</p>
 */
@RestController
public class EventStreamController {

    private final EventBroker broker;
    private final long streamMillis;

    public EventStreamController(EventBroker broker,
                                 @Value("${aerosync.events.stream-minutes:15}") long streamMinutes) {
        this.broker = broker;
        this.streamMillis = streamMinutes * 60_000L;
    }

    @GetMapping(path = "/api/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(AuthenticatedUser user,
                             @RequestParam(name = "airports", required = false) String airports,
                             @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId,
                             HttpServletResponse response) throws IOException {
        AirportScope scope = narrowedScope(user.scope(), airports);
        Long resumeAfter = parseEventId(lastEventId);
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        SseEmitter emitter = new SseEmitter(streamMillis);
        EventBroker.Subscription subscription = broker.subscribe(scope, resumeAfter, new SseEventSink(emitter));
        emitter.onCompletion(() -> broker.unsubscribe(subscription.id()));
        emitter.onTimeout(() -> broker.unsubscribe(subscription.id()));
        emitter.onError(e -> broker.unsubscribe(subscription.id()));
        return emitter;
    }

    /** The requested airports, all of which must be in the user's scope (403 otherwise). */
    static AirportScope narrowedScope(AirportScope scope, String airports) {
        List<String> requested = AirportScope.parseCsv(airports);
        if (requested.isEmpty()) {
            return scope;
        }
        for (String airport : requested) {
            if (!scope.includes(airport)) {
                throw new AccessForbiddenException("Not authorized to subscribe to airport " + airport);
            }
        }
        return AirportScope.of(requested);
    }

    static Long parseEventId(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long id = Long.parseLong(value.trim());
            return id < 0 ? null : id;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
