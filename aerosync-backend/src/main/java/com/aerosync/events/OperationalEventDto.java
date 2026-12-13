package com.aerosync.events;

import com.aerosync.model.OperationalEvent;

import java.time.Instant;
import java.util.Map;

/** An operational event as clients receive it (REST activity and the real-time stream). */
public record OperationalEventDto(long id, String type, Long disruptionId, Long proposalId, String airport,
                                  Integer hop, String actor, String summary, Map<String, Object> payload,
                                  Instant createdAt) {

    public static OperationalEventDto of(OperationalEvent event) {
        return new OperationalEventDto(event.getId(), event.getEventType(), event.getDisruptionId(),
                event.getProposalId(), event.getAirportCode(), event.getHop(), event.getActor(), event.getSummary(),
                event.getPayload(), event.getCreatedAt());
    }
}
