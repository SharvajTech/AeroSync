package com.aerosync.dto.propagation;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A disruption as the unified dashboard lists it.
 *
 * @param workflow   NETWORK: shared disruption with propagation and airport-specific
 *                   proposals ({@code /api/proposals}); SINGLE_FLIGHT: the resolution
 *                   engine of {@code /api/agents}
 * @param airports   involved airports (NETWORK only)
 * @param myHop      smallest hop of the user's airports in it (null when the user only
 *                   sees it through a flight of theirs)
 * @param pendingForMe pending proposals at airports the user may decide
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DisruptionSummaryDto(Long id, String flightNumber, UUID flightId, String type, String status,
                                   String severity, Double confidence, String description, Integer delayMinutes,
                                   String originAirport, String destinationAirport, String detectionSource,
                                   String detectionRule, String reportedBy, LocalDateTime detectedAt,
                                   LocalDateTime updatedAt, String workflow, String propagationStatus,
                                   Integer propagationMaxDepth, String propagationNote, Integer affectedFlights,
                                   List<InvolvedAirportDto> airports, Integer myHop, long pendingForMe,
                                   long decisionsVisible, boolean actionable) {
}
