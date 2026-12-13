package com.aerosync.dto.propagation;

import java.util.UUID;

/**
 * Body of {@code POST /api/disruptions}.
 *
 * @param flightId       operational-network flight ({@code flight_instances.flight_id})
 * @param idempotencyKey optional client-chosen key; repeating it returns the same disruption
 */
public record ReportDisruptionRequest(UUID flightId, String type, Integer delayMinutes, String severity,
                                      String description, String idempotencyKey) {
}
