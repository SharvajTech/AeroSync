package com.aerosync.model;

/**
 * Actions the network resolution engine proposes. Executable ones change
 * {@code flight_instances} (and rotation dependencies) when applied; advisory
 * ones are carried out by the operator outside AeroSync.
 */
public enum ProposalActionType {
    /** Re-time the flight to its expected departure (executable). */
    DELAY_ADJUSTMENT(true),
    /** Swap aircraft with a later departure of the same type at the same airport (executable). */
    AIRCRAFT_SWAP(true),
    /** Hold a connecting flight for late connecting passengers (executable re-time). */
    CONNECTION_HOLD(true),
    /** Rebook connecting passengers who will miss their connection (advisory: no passenger records). */
    PASSENGER_REBOOKING(false),
    /** Assign a reserve crew for a flight whose crew arrives late (advisory: no crew roster). */
    CREW_REALLOCATION(false),
    /** Prepare for a late inbound arrival: stand, ground handling (advisory). */
    ARRIVAL_REPLAN(false);

    private final boolean executable;

    ProposalActionType(boolean executable) {
        this.executable = executable;
    }

    public boolean executable() {
        return executable;
    }
}
