package com.aerosync.dto.propagation;

import java.time.Instant;

/** One entry of the approval history. */
public record DecisionDto(long id, long proposalId, String proposalTitle, String actionType, String airport, int hop,
                          String decision, String actor, String reason, long proposalVersion, Instant createdAt) {
}
