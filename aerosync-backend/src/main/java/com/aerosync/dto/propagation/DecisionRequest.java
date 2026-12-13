package com.aerosync.dto.propagation;

/**
 * Body of the proposal decision endpoints.
 *
 * @param version the proposal version the decision is based on (required)
 * @param reason  required to reject; optional note when accepting
 */
public record DecisionRequest(Long version, String reason) {
}
