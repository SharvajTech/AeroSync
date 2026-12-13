package com.aerosync.dto.propagation;

/**
 * An airport involved in a shared disruption. Proposal counts include only
 * proposals the requesting user may see.
 */
public record InvolvedAirportDto(String airport, int hop, String involvement, int affectedFlights,
                                 Integer maxExpectedDelayMinutes, String proposalStatus, String proposalNote,
                                 boolean mine, boolean canOperate, long pending, long accepted, long rejected,
                                 long executed) {
}
