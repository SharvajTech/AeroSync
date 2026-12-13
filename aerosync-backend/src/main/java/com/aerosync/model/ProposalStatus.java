package com.aerosync.model;

/** Lifecycle of an airport-specific resolution proposal. */
public enum ProposalStatus {
    /** Waiting for a decision by the airport's controller. */
    PENDING,
    /** Accepted by the airport's controller; not yet carried out. */
    ACCEPTED,
    /** Rejected by the airport's controller (kept for the audit history). */
    REJECTED,
    /** No longer valid: the assumptions it was based on changed, or another alternative was chosen. */
    SUPERSEDED,
    /** Accepted and carried out on the flight records (executable proposals only). */
    EXECUTED
}
