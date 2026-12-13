package com.aerosync.dto.propagation;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A flight reached by a shared disruption, with the decisions about it the user may see. */
public record PropagatedFlightDto(UUID flightId, String flightNumber, String origin, String destination,
                                  Instant scheduledDeparture, Instant scheduledArrival, String status,
                                  Integer recordedDelayMinutes, int expectedDelayMinutes, int hop,
                                  UUID parentFlightId, String dependencyType, List<String> path,
                                  Integer slackMinutes, double pathImpactWeight, String impactNote,
                                  String aircraftRegistration, String aircraftType,
                                  List<FlightDecisionDto> decisions) {

    /** A proposal touching this flight (decided ones, or pending ones of the user's airports). */
    public record FlightDecisionDto(long proposalId, String airport, int hop, String actionType, String title,
                                    String status) {
    }
}
