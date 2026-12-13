package com.aerosync.dto.propagation;

import com.aerosync.model.ResolutionProposal;
import com.aerosync.security.AirportScope;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * An airport-specific resolution proposal.
 *
 * @param version   send it back with accept/reject/execute (optimistic locking)
 * @param canDecide the user is an operations controller of this airport and it is pending
 * @param canExecute accepted, executable, and the user may apply it
 */
public record ProposalDto(long id, long disruptionId, String airport, int hop, int revision, String actionType,
                          String title, String reason, List<String> affectedFlightIds,
                          Map<String, Object> expectedImpact, List<String> tradeOffs,
                          List<Map<String, Object>> constraints, List<Map<String, Object>> upstreamDecisions,
                          Map<String, Object> plannedChanges, boolean executable, String status, long version,
                          Instant createdAt, Instant updatedAt, Instant decidedAt, String decidedBy,
                          String decisionReason, Instant executedAt, String executedBy, Instant supersededAt,
                          String supersededReason, boolean canDecide, boolean canExecute) {

    public static ProposalDto of(ResolutionProposal p, AirportScope scope, boolean operator) {
        boolean mine = operator && scope.canOperate(p.getAirportCode());
        String status = p.getStatus().name();
        return new ProposalDto(p.getId(), p.getDisruptionId(), p.getAirportCode(), p.getHop(), p.getRevision(),
                p.getActionType().name(), p.getTitle(), p.getReason(), p.getAffectedFlightIds(), p.getExpectedImpact(),
                p.getTradeOffs(), p.getConstraintsChecked(), p.getUpstreamDecisions(), p.getPlannedChanges(),
                Boolean.TRUE.equals(p.getExecutable()), status, p.getVersion() == null ? 0L : p.getVersion(),
                p.getCreatedAt(), p.getUpdatedAt(), p.getDecidedAt(), p.getDecidedBy(), p.getDecisionReason(),
                p.getExecutedAt(), p.getExecutedBy(), p.getSupersededAt(), p.getSupersededReason(),
                mine && "PENDING".equals(status),
                mine && "ACCEPTED".equals(status) && Boolean.TRUE.equals(p.getExecutable()));
    }
}
