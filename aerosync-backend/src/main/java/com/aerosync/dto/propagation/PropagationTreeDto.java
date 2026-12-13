package com.aerosync.dto.propagation;

import java.util.List;
import java.util.UUID;

/**
 * The propagation of a shared disruption: the reached flights by hop and the
 * dependencies between them, for the connected-flight graph.
 */
public record PropagationTreeDto(long disruptionId, UUID rootFlightId, int maxDepth, String propagationStatus,
                                 String propagationNote, List<PropagatedFlightDto> flights,
                                 List<EdgeDto> edges, List<InvolvedAirportDto> airports) {

    public record EdgeDto(UUID dependencyId, UUID sourceFlightId, UUID targetFlightId, String type,
                          double impactWeight, Integer minimumConnectionMinutes) {
    }
}
