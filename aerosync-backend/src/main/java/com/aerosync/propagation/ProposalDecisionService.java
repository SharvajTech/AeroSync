package com.aerosync.propagation;

import com.aerosync.events.EventPublisher;
import com.aerosync.events.EventTypes;
import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.OperationNotAvailableException;
import com.aerosync.exception.ResourceNotFoundException;
import com.aerosync.exception.StateConflictException;
import com.aerosync.model.Disruption;
import com.aerosync.model.Disruption.DisruptionStatus;
import com.aerosync.model.DisruptionAirport;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.repository.DisruptionAirportRepository;
import com.aerosync.repository.ResolutionProposalRepository;
import com.aerosync.security.AuthenticatedUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Accepting, rejecting and applying airport-specific proposals.
 *
 * <p>Each decision runs in one transaction that first locks the disruption
 * row, so decisions on the same disruption happen one after the other. The
 * client sends the proposal version it saw; a different version (someone else
 * decided first) is a 409 {@code version_conflict}. A proposal generated from
 * assumptions that changed since is superseded and refused with 409
 * {@code stale_proposal}. Only an operations controller of the proposal's
 * airport may decide; an upstream decision never decides for another
 * airport. Accepting never executes: applying is a separate action, only for
 * executable proposals. After the decision commits, expected delays are
 * re-propagated and downstream airports re-evaluated.</p>
 */
@Slf4j
@Service
public class ProposalDecisionService {

    public enum Decision { ACCEPT, REJECT, EXECUTE }

    private final DisruptionWorkflowService workflow;
    private final ResolutionProposalRepository proposals;
    private final DisruptionAirportRepository airports;
    private final ProposalExecutor executor;
    private final EventPublisher events;
    private final TransactionRunner transactions;
    private final Clock clock;

    public ProposalDecisionService(DisruptionWorkflowService workflow, ResolutionProposalRepository proposals,
                                   DisruptionAirportRepository airports, ProposalExecutor executor,
                                   EventPublisher events, TransactionRunner transactions, Clock clock) {
        this.workflow = workflow;
        this.proposals = proposals;
        this.airports = airports;
        this.executor = executor;
        this.events = events;
        this.transactions = transactions;
        this.clock = clock;
    }

    public ResolutionProposal accept(long proposalId, Long expectedVersion, String note, AuthenticatedUser user) {
        return decide(proposalId, expectedVersion, Decision.ACCEPT, note, user);
    }

    public ResolutionProposal reject(long proposalId, Long expectedVersion, String reason, AuthenticatedUser user) {
        if (reason == null || reason.isBlank()) {
            throw new InvalidRequestParameterException("A reason is required to reject a proposal");
        }
        if (reason.length() > 1000) {
            throw new InvalidRequestParameterException("reason must be at most 1000 characters");
        }
        return decide(proposalId, expectedVersion, Decision.REJECT, reason.trim(), user);
    }

    public ResolutionProposal execute(long proposalId, Long expectedVersion, AuthenticatedUser user) {
        return decide(proposalId, expectedVersion, Decision.EXECUTE, null, user);
    }

    private record Result(ResolutionProposal proposal, StateConflictException conflict, long disruptionId, int hop,
                          boolean reevaluate) {
    }

    private ResolutionProposal decide(long proposalId, Long expectedVersion, Decision decision, String text,
                                      AuthenticatedUser user) {
        user.requireOperatorRole();
        if (expectedVersion == null) {
            throw new InvalidRequestParameterException("version is required (the proposal version you decided on)");
        }
        Result result = transactions.inNewTransaction(() -> decideInTransaction(proposalId, expectedVersion, decision,
                text, user));
        if (result.reevaluate()) {
            workflow.afterDecision(result.disruptionId(), result.hop());
        }
        if (result.conflict() != null) {
            throw result.conflict();
        }
        return proposals.findById(proposalId).orElse(result.proposal());
    }

    private Result decideInTransaction(long proposalId, long expectedVersion, Decision decision, String text,
                                       AuthenticatedUser user) {
        long disruptionId = proposals.findDisruptionIdById(proposalId)
                .orElseThrow(() -> new ResourceNotFoundException("Proposal not found: " + proposalId));
        // Lock first, then read the proposal: its state is current, no other decision interleaves.
        Disruption disruption = workflow.lockNetwork(disruptionId);
        ResolutionProposal proposal = proposals.findById(proposalId)
                .orElseThrow(() -> new ResourceNotFoundException("Proposal not found: " + proposalId));
        authorize(disruption, proposal, user);

        long currentVersion = proposal.getVersion() == null ? 0L : proposal.getVersion();
        if (currentVersion != expectedVersion) {
            throw conflict("version_conflict", "Proposal " + proposalId + " was changed by "
                    + (proposal.getDecidedBy() == null ? "someone else" : proposal.getDecidedBy())
                    + " in the meantime; reload it", proposal);
        }
        if (disruption.getStatus() == DisruptionStatus.RESOLVED) {
            throw conflict("invalid_state", "Disruption " + disruptionId + " is resolved", proposal);
        }
        ProposalStatus required = decision == Decision.EXECUTE ? ProposalStatus.ACCEPTED : ProposalStatus.PENDING;
        if (proposal.getStatus() != required) {
            throw conflict("invalid_state", "Proposal " + proposalId + " is " + proposal.getStatus()
                    + (decision == Decision.EXECUTE ? "; only an accepted proposal can be applied"
                    : "; only a pending proposal can be decided"), proposal);
        }
        if (decision == Decision.EXECUTE && !Boolean.TRUE.equals(proposal.getExecutable())) {
            throw new OperationNotAvailableException("Proposal " + proposalId + " is advisory ("
                    + proposal.getActionType() + "): carry it out outside AeroSync; accepting it already recorded "
                    + "the decision");
        }

        Instant now = Instant.now(clock);
        // Generated from assumptions that changed since? Then it is superseded, not decided.
        List<ResolutionProposal> all = proposals.findByDisruptionIdOrderByIdAsc(disruptionId);
        String fingerprint = BasisFingerprint.of(disruption, proposal.getHop(), all);
        if (!fingerprint.equals(proposal.getBasisFingerprint())) {
            boolean wasAccepted = proposal.getStatus() == ProposalStatus.ACCEPTED;
            workflow.supersede(proposal, "Assumptions changed before the decision (an upstream decision or the "
                    + "disruption was updated)", now);
            if (wasAccepted) {
                workflow.recordDecision(proposal, ProposalStatus.SUPERSEDED, DisruptionWorkflowService.ACTOR_SYSTEM,
                        proposal.getSupersededReason(), now);
            }
            events.publish(EventTypes.PROPOSALS_SUPERSEDED, disruptionId, proposalId, proposal.getAirportCode(),
                    proposal.getHop(), DisruptionWorkflowService.ACTOR_SYSTEM, "Proposal \"" + proposal.getTitle()
                            + "\" at " + proposal.getAirportCode() + " was based on outdated assumptions",
                    DisruptionWorkflowService.proposalPayload(proposal), Set.of(proposal.getAirportCode()));
            StateConflictException stale = conflict("stale_proposal", "Proposal " + proposalId + " was based on "
                    + "assumptions that changed; new proposals are being generated", proposal);
            return new Result(proposal, stale, disruptionId, proposal.getHop(), true);
        }

        return switch (decision) {
            case ACCEPT -> accept(disruption, proposal, text, user, now);
            case REJECT -> reject(disruption, proposal, text, user, now);
            case EXECUTE -> execute(disruption, proposal, user, now);
        };
    }

    private Result accept(Disruption disruption, ResolutionProposal proposal, String note, AuthenticatedUser user,
                          Instant now) {
        proposal.setStatus(ProposalStatus.ACCEPTED);
        proposal.setDecidedAt(now);
        proposal.setDecidedBy(user.username());
        proposal.setDecisionReason(note == null || note.isBlank() ? null
                : DisruptionWorkflowService.truncate(note.trim(), 1000));
        proposal.setUpdatedAt(now);
        long decidedOn = proposal.getVersion() == null ? 0L : proposal.getVersion();
        ResolutionProposal saved = proposals.saveAndFlush(proposal);
        workflow.recordDecision(saved, ProposalStatus.ACCEPTED, user.username(), saved.getDecisionReason(), now, decidedOn);

        // The other pending alternatives for the same flights at this airport are no longer needed.
        Set<UUID> flights = new HashSet<>();
        saved.getAffectedFlightIds().forEach(id -> flights.add(UUID.fromString(id)));
        DisruptionAirport airport = airports.findByDisruptionIdAndAirportCode(disruption.getId(), saved.getAirportCode())
                .orElseThrow();
        List<ResolutionProposal> all = proposals.findByDisruptionIdOrderByIdAsc(disruption.getId());
        workflow.supersedePending(disruption, airport, all.stream().filter(p -> !p.getId().equals(saved.getId())).toList(),
                flights, "Alternative chosen: " + saved.getTitle(), now);

        if (saved.getHop() == 0) {
            if (disruption.getApprovedAt() == null) {
                disruption.setApprovedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
                disruption.setApprovedBy(user.username());
            }
            workflow.changeStatus(disruption, DisruptionStatus.RESOLVING, "Accepted at " + saved.getAirportCode()
                    + " by " + user.username());
        }
        disruption.setUpdatedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
        publishDecision(EventTypes.PROPOSAL_ACCEPTED, disruption, saved, user, "Accepted at " + saved.getAirportCode()
                + " by " + user.username() + ": " + saved.getTitle()
                + (saved.getExecutable() ? " (not applied yet)" : " (advisory: carried out outside AeroSync)"));
        log.info("event=proposal_decision decision=ACCEPTED proposal={} disruption={} airport={} hop={} user={}",
                saved.getId(), disruption.getId(), saved.getAirportCode(), saved.getHop(), user.username());
        return new Result(saved, null, disruption.getId(), saved.getHop(), true);
    }

    private Result reject(Disruption disruption, ResolutionProposal proposal, String reason, AuthenticatedUser user,
                          Instant now) {
        proposal.setStatus(ProposalStatus.REJECTED);
        proposal.setDecidedAt(now);
        proposal.setDecidedBy(user.username());
        proposal.setDecisionReason(DisruptionWorkflowService.truncate(reason, 1000));
        proposal.setUpdatedAt(now);
        long decidedOn = proposal.getVersion() == null ? 0L : proposal.getVersion();
        ResolutionProposal saved = proposals.saveAndFlush(proposal);
        workflow.recordDecision(saved, ProposalStatus.REJECTED, user.username(), reason, now, decidedOn);
        if (saved.getHop() == 0) {
            disruption.setRejectedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
            disruption.setRejectedBy(user.username());
            disruption.setRejectionCount((disruption.getRejectionCount() == null ? 0 : disruption.getRejectionCount()) + 1);
        }
        disruption.setUpdatedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
        publishDecision(EventTypes.PROPOSAL_REJECTED, disruption, saved, user, "Rejected at " + saved.getAirportCode()
                + " by " + user.username() + ": " + saved.getTitle() + " (" + reason + ")");
        log.info("event=proposal_decision decision=REJECTED proposal={} disruption={} airport={} hop={} user={}",
                saved.getId(), disruption.getId(), saved.getAirportCode(), saved.getHop(), user.username());
        // A rejection changes no assumption downstream; this airport's other proposals stay.
        return new Result(saved, null, disruption.getId(), saved.getHop(), false);
    }

    private Result execute(Disruption disruption, ResolutionProposal proposal, AuthenticatedUser user, Instant now) {
        ProposalExecutor.Outcome outcome = executor.apply(proposal);
        if (!outcome.applied()) {
            workflow.supersede(proposal, outcome.conflict(), now);
            workflow.recordDecision(proposal, ProposalStatus.SUPERSEDED, DisruptionWorkflowService.ACTOR_SYSTEM,
                    outcome.conflict(), now);
            publishDecision(EventTypes.DECISION_SUPERSEDED, disruption, proposal, user, "Could not apply \""
                    + proposal.getTitle() + "\" at " + proposal.getAirportCode() + ": " + outcome.conflict());
            return new Result(proposal, conflict("flight_changed", outcome.conflict(), proposal), disruption.getId(),
                    proposal.getHop(), true);
        }
        proposal.setStatus(ProposalStatus.EXECUTED);
        proposal.setExecutedAt(now);
        proposal.setExecutedBy(user.username());
        proposal.setUpdatedAt(now);
        long decidedOn = proposal.getVersion() == null ? 0L : proposal.getVersion();
        ResolutionProposal saved = proposals.saveAndFlush(proposal);
        workflow.recordDecision(saved, ProposalStatus.EXECUTED, user.username(), null, now, decidedOn);
        disruption.setUpdatedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("changed_flight_ids", outcome.changedFlightIds());
        publishDecision(EventTypes.PROPOSAL_EXECUTED, disruption, saved, user, "Applied at " + saved.getAirportCode()
                + " by " + user.username() + ": " + saved.getTitle(), extra);
        log.info("event=proposal_decision decision=EXECUTED proposal={} disruption={} airport={} flights_changed={} user={}",
                saved.getId(), disruption.getId(), saved.getAirportCode(), outcome.changedFlightIds().size(),
                user.username());
        return new Result(saved, null, disruption.getId(), saved.getHop(), true);
    }

    private void publishDecision(String type, Disruption disruption, ResolutionProposal proposal, AuthenticatedUser user,
                                 String summary) {
        publishDecision(type, disruption, proposal, user, summary, Map.of());
    }

    private void publishDecision(String type, Disruption disruption, ResolutionProposal proposal, AuthenticatedUser user,
                                 String summary, Map<String, Object> extra) {
        Map<String, Object> payload = DisruptionWorkflowService.proposalPayload(proposal);
        payload.putAll(extra);
        events.publish(type, disruption.getId(), proposal.getId(), proposal.getAirportCode(), proposal.getHop(),
                user.username(), summary, payload,
                workflow.downstreamAudience(disruption.getId(), proposal.getAirportCode(), proposal.getHop()));
    }

    /**
     * 404 when the user cannot see the disruption at all (its existence is not
     * revealed), 403 when they can see it but are not a controller of the
     * proposal's airport.
     */
    private void authorize(Disruption disruption, ResolutionProposal proposal, AuthenticatedUser user) {
        List<DisruptionAirport> involved = airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruption.getId());
        if (!DisruptionVisibility.canView(user.scope(), disruption, involved)) {
            throw new ResourceNotFoundException("Proposal not found: " + proposal.getId());
        }
        if (!user.scope().canOperate(proposal.getAirportCode())) {
            throw new AccessForbiddenException("Proposal " + proposal.getId() + " belongs to "
                    + proposal.getAirportCode() + "; only its operations controllers can decide it");
        }
    }

    private static StateConflictException conflict(String code, String message, ResolutionProposal proposal) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("proposal_id", proposal.getId());
        details.put("status", proposal.getStatus().name());
        details.put("version", proposal.getVersion());
        if (proposal.getDecidedBy() != null) {
            details.put("decided_by", proposal.getDecidedBy());
        }
        return new StateConflictException(code, message, details);
    }
}
