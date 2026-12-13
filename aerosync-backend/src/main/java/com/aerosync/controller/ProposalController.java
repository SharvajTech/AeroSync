package com.aerosync.controller;

import com.aerosync.dto.propagation.DecisionRequest;
import com.aerosync.dto.propagation.ProposalDto;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.ProposalDecisionService;
import com.aerosync.repository.ResolutionProposalRepository;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Decisions on airport-specific resolution proposals (Stage 5).
 *
 * <ul>
 *   <li>{@code POST /api/proposals/{id}/accept} {@code {"version": 3}}: records the decision; does not execute.</li>
 *   <li>{@code POST /api/proposals/{id}/reject} {@code {"version": 3, "reason": "..."}}: reason required.</li>
 *   <li>{@code POST /api/proposals/{id}/execute} {@code {"version": 4}}: applies an accepted, executable proposal.</li>
 *   <li>{@code GET /api/proposals?status=PENDING&airport=BLR}: proposals at the user's own airports.</li>
 * </ul>
 * Only operations controllers of the proposal's airport may decide (403);
 * 409 with {@code code} {@code version_conflict}, {@code stale_proposal},
 * {@code invalid_state}, {@code flight_changed} or {@code not_available}
 * when the decision cannot be applied to the current state.
 */
@RestController
@RequestMapping("/api/proposals")
public class ProposalController {

    private final ProposalDecisionService decisions;
    private final ResolutionProposalRepository proposals;

    public ProposalController(ProposalDecisionService decisions, ResolutionProposalRepository proposals) {
        this.decisions = decisions;
        this.proposals = proposals;
    }

    @PostMapping("/{id}/accept")
    public ResponseEntity<ProposalDto> accept(AuthenticatedUser user, @PathVariable("id") long id,
                                              @RequestBody(required = false) DecisionRequest request) {
        ResolutionProposal result = decisions.accept(id, version(request), request == null ? null : request.reason(), user);
        return ResponseEntity.ok(ProposalDto.of(result, user.scope(), user.canOperate()));
    }

    @PostMapping("/{id}/reject")
    public ResponseEntity<ProposalDto> reject(AuthenticatedUser user, @PathVariable("id") long id,
                                              @RequestBody(required = false) DecisionRequest request) {
        ResolutionProposal result = decisions.reject(id, version(request), request == null ? null : request.reason(), user);
        return ResponseEntity.ok(ProposalDto.of(result, user.scope(), user.canOperate()));
    }

    @PostMapping("/{id}/execute")
    public ResponseEntity<ProposalDto> execute(AuthenticatedUser user, @PathVariable("id") long id,
                                               @RequestBody(required = false) DecisionRequest request) {
        ResolutionProposal result = decisions.execute(id, version(request), user);
        return ResponseEntity.ok(ProposalDto.of(result, user.scope(), user.canOperate()));
    }

    /** Proposals at the user's own airports (never other airports' pending proposals). */
    @GetMapping
    @Transactional(readOnly = true)
    public ResponseEntity<List<ProposalDto>> mine(AuthenticatedUser user,
                                                  @RequestParam(name = "airport", required = false) String airport,
                                                  @RequestParam(name = "status", defaultValue = "PENDING") String status) {
        AirportScope scope = user.scope().narrowTo(AirportScope.parseCsv(airport));
        ProposalStatus wanted;
        try {
            wanted = ProposalStatus.valueOf(status.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestParameterException("Unknown status: " + status);
        }
        if (scope.isUnrestricted() || scope.airports().isEmpty()) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(proposals.findByAirportCodeInAndStatusIn(scope.airports(), List.of(wanted)).stream()
                .sorted(Comparator.comparing(ResolutionProposal::getId).reversed())
                .limit(200)
                .map(p -> ProposalDto.of(p, user.scope(), user.canOperate()))
                .toList());
    }

    private static Long version(DecisionRequest request) {
        return request == null ? null : request.version();
    }
}
