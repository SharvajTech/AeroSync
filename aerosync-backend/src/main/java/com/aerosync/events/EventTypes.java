package com.aerosync.events;

/** Types of operational events (table {@code operational_events}). */
public final class EventTypes {

    public static final String DISRUPTION_CREATED = "DISRUPTION_CREATED";
    public static final String DISRUPTION_PROPAGATED = "DISRUPTION_PROPAGATED";
    public static final String PROPAGATION_UPDATED = "PROPAGATION_UPDATED";
    public static final String PROPAGATION_FAILED = "PROPAGATION_FAILED";
    public static final String DISRUPTION_STATUS_CHANGED = "DISRUPTION_STATUS_CHANGED";
    public static final String PROPOSALS_GENERATED = "PROPOSALS_GENERATED";
    public static final String PROPOSAL_GENERATION_FAILED = "PROPOSAL_GENERATION_FAILED";
    public static final String PROPOSALS_SUPERSEDED = "PROPOSALS_SUPERSEDED";
    public static final String PROPOSAL_ACCEPTED = "PROPOSAL_ACCEPTED";
    public static final String PROPOSAL_REJECTED = "PROPOSAL_REJECTED";
    public static final String PROPOSAL_EXECUTED = "PROPOSAL_EXECUTED";
    public static final String DECISION_SUPERSEDED = "DECISION_SUPERSEDED";

    private EventTypes() {
    }
}
