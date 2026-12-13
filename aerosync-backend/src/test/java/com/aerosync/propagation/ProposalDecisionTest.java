package com.aerosync.propagation;

import com.aerosync.events.EventTypes;
import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.OperationNotAvailableException;
import com.aerosync.exception.ResourceNotFoundException;
import com.aerosync.exception.StateConflictException;
import com.aerosync.model.DependencyType;
import com.aerosync.model.Disruption.DisruptionStatus;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.DisruptionAirport.ProposalGenerationStatus;
import com.aerosync.model.FlightDependency;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.FlightInstanceStatus;
import com.aerosync.model.OperationalEvent;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalDecision;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.DisruptionWorkflowService.ReportCommand;
import com.aerosync.security.AuthenticatedUser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.aerosync.propagation.NetworkFixture.BLR_OPS;
import static com.aerosync.propagation.NetworkFixture.BOM_OPS;
import static com.aerosync.propagation.NetworkFixture.BOM_VIEWER;
import static com.aerosync.propagation.NetworkFixture.CCU_OPS;
import static com.aerosync.propagation.NetworkFixture.DEL_OPS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Airport-specific decisions on a shared disruption: decision propagation
 * (B), authorization (D), concurrency and stale proposals (E), execution.
 */
class ProposalDecisionTest {

    private final NetworkFixture fx = new NetworkFixture().withDefaultNetwork();
    private final long id = fx.workflow.report(new ReportCommand(fx.id("AI101"), DisruptionType.AIRCRAFT_FAULT, 120,
            null, null, "decision-test"), BOM_OPS).disruption().getId();

    private ResolutionProposal pending(String airport, ProposalActionType type) {
        return fx.proposals(id, airport, ProposalStatus.PENDING).stream().filter(p -> p.getActionType() == type)
                .findFirst().orElseThrow(() -> new AssertionError("no pending " + type + " at " + airport));
    }

    private ResolutionProposal reload(ResolutionProposal proposal) {
        return fx.proposalRepository.findById(proposal.getId()).orElseThrow();
    }

    // ── B. Decision propagation ─────────────────────────────────────────────

    @Test
    void bomAcceptingASwapReachesBlrAndDelAndChangesTheirProposals() {
        ResolutionProposal swap = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        ResolutionProposal blrRetime = pending("BLR", ProposalActionType.DELAY_ADJUSTMENT);

        ResolutionProposal accepted = fx.decisions.accept(swap.getId(), swap.getVersion(), null, BOM_OPS);
        assertEquals(ProposalStatus.ACCEPTED, accepted.getStatus());
        assertEquals("bom.ops", accepted.getDecidedBy());
        assertNotNull(accepted.getDecidedAt());
        assertEquals(1L, accepted.getVersion());
        // The BOM alternative is superseded; nothing was executed.
        assertEquals(ProposalStatus.SUPERSEDED, reload(pending0("BOM", ProposalActionType.DELAY_ADJUSTMENT)).getStatus());
        assertEquals(0, fx.f("AI101").getDelayMinutes());
        assertEquals(DisruptionStatus.RESOLVING, fx.disruption(id).getStatus());

        // The decision is persisted with operator, airport and time.
        ProposalDecision decision = fx.decisionRepository.findByProposalIdOrderByIdAsc(swap.getId()).get(0);
        assertEquals(ProposalStatus.ACCEPTED, decision.getDecision());
        assertEquals("bom.ops", decision.getActor());
        assertEquals("BOM", decision.getAirportCode());
        assertEquals(0L, decision.getProposalVersion());

        // BLR and DEL receive the decision event.
        OperationalEvent event = fx.events(EventTypes.PROPOSAL_ACCEPTED).get(0);
        assertEquals(Set.of("BOM", "BLR", "DEL", "HYD"), event.getAudience());

        // BLR's earlier proposal was based on the unmitigated delay: superseded, and AI102 now leaves on time.
        assertEquals(ProposalStatus.SUPERSEDED, reload(blrRetime).getStatus());
        assertTrue(fx.proposals(id, "BLR", ProposalStatus.PENDING).isEmpty());
        assertEquals(ProposalGenerationStatus.NONE_NEEDED, airport("BLR").getProposalStatus());
        assertEquals("No delay expected here after 1 upstream decision(s)", airport("BLR").getProposalNote());
        assertEquals(0, record("AI102").getExpectedDelayMinutes());
        assertEquals(0, record("AI103").getExpectedDelayMinutes());
        assertEquals(1, fx.events(EventTypes.PROPAGATION_UPDATED).size());
    }

    @Test
    void anAirportsOwnDecisionSupersedesItsPendingProposalsThatNoLongerApply() {
        // AI202 leaves BOM 20 min after AI101 and shares a ground resource with it (weight 0.5): a 120 min AI101
        // delay gives AI202 (120 - 20) * 0.5 = 50 min, so BOM is offered "re-time AI202 +50". Once BOM swaps AI101's
        // aircraft, AI101 is (nearly) on time and that re-time is based on a delay that no longer exists. The
        // airport's own decision does not change its basis fingerprint, so this used to stay pending and acceptable.
        NetworkFixture net = new NetworkFixture().withDefaultNetwork();
        FlightInstance ai202 = net.flight("AI202", "BOM", "CCU", "03:20", "05:30", null);
        net.constraint(net.f("AI101"), ai202, 0.5);
        long disruption = net.workflow.report(new ReportCommand(net.id("AI101"), DisruptionType.AIRCRAFT_FAULT, 120,
                null, null, "own-decision-test"), BOM_OPS).disruption().getId();
        ResolutionProposal staleRetime = net.proposals(disruption, "BOM", ProposalStatus.PENDING).stream()
                .filter(p -> p.getActionType() == ProposalActionType.DELAY_ADJUSTMENT
                        && p.getAffectedFlightIds().equals(List.of(net.id("AI202").toString())))
                .findFirst().orElseThrow(() -> new AssertionError("no pending AI202 re-time at BOM"));
        assertTrue(staleRetime.getActionKey().endsWith(":50"), staleRetime.getActionKey());
        ResolutionProposal swap = net.proposals(disruption, "BOM", ProposalStatus.PENDING).stream()
                .filter(p -> p.getActionType() == ProposalActionType.AIRCRAFT_SWAP).findFirst().orElseThrow();

        net.decisions.accept(swap.getId(), swap.getVersion(), null, BOM_OPS);

        ResolutionProposal after = net.proposalRepository.findById(staleRetime.getId()).orElseThrow();
        assertEquals(ProposalStatus.SUPERSEDED, after.getStatus(), "the +50 re-time no longer applies");
        assertTrue(net.proposals(disruption, "BOM", ProposalStatus.PENDING).stream()
                        .noneMatch(p -> p.getAffectedFlightIds().contains(net.id("AI202").toString())
                                && p.getActionKey().endsWith(":50")),
                "no pending proposal still carries the old delay");
        StateConflictException ex = assertThrows(StateConflictException.class,
                () -> net.decisions.accept(after.getId(), after.getVersion(), null, BOM_OPS));
        assertEquals("invalid_state", ex.code());
    }

    @Test
    void downstreamAirportsGetTheirOwnProposalsBasedOnTheUpstreamDecision() {
        ResolutionProposal retime = pending("BOM", ProposalActionType.DELAY_ADJUSTMENT);
        fx.decisions.accept(retime.getId(), retime.getVersion(), "No spare aircraft crew", BOM_OPS);

        ResolutionProposal blr = pending("BLR", ProposalActionType.DELAY_ADJUSTMENT);
        assertEquals(2, blr.getRevision().intValue(), "regenerated after the upstream decision");
        assertEquals(1, blr.getUpstreamDecisions().size());
        Map<String, Object> upstream = blr.getUpstreamDecisions().get(0);
        assertEquals(retime.getId(), ((Number) upstream.get("proposal_id")).longValue());
        assertEquals("BOM", upstream.get("airport"));
        assertEquals("ACCEPTED", upstream.get("status"));
        assertEquals("bom.ops", upstream.get("decided_by"));

        ResolutionProposal del = pending("DEL", ProposalActionType.DELAY_ADJUSTMENT);
        assertEquals(1, del.getUpstreamDecisions().size());
        // Downstream proposals stay pending: BOM's approval does not approve them.
        assertEquals(ProposalStatus.PENDING, blr.getStatus());
        assertEquals(ProposalStatus.PENDING, del.getStatus());
    }

    @Test
    void blrDecidesIndependentlyAndDelSeesIt() {
        ResolutionProposal blr = pending("BLR", ProposalActionType.DELAY_ADJUSTMENT);
        fx.decisions.accept(blr.getId(), blr.getVersion(), null, BLR_OPS);

        OperationalEvent event = fx.events(EventTypes.PROPOSAL_ACCEPTED).get(0);
        assertEquals("BLR", event.getAirportCode());
        assertTrue(event.getAudience().containsAll(Set.of("BLR", "DEL")));
        assertFalse(event.getAudience().contains("BOM"), "upstream airports see downstream decisions only with access");

        ResolutionProposal del = pending("DEL", ProposalActionType.DELAY_ADJUSTMENT);
        assertEquals(1, del.getUpstreamDecisions().size());
        assertEquals("BLR", del.getUpstreamDecisions().get(0).get("airport"));
        // BOM's own proposals are untouched by BLR's decision.
        assertEquals(2, fx.proposals(id, "BOM", ProposalStatus.PENDING).size());
    }

    @Test
    void anAcceptedDownstreamDecisionIsSupersededWhenTheUpstreamDecisionInvalidatesIt() {
        ResolutionProposal blr = pending("BLR", ProposalActionType.DELAY_ADJUSTMENT);
        fx.decisions.accept(blr.getId(), blr.getVersion(), null, BLR_OPS);
        assertEquals(ProposalStatus.ACCEPTED, reload(blr).getStatus());

        ResolutionProposal swap = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        fx.decisions.accept(swap.getId(), swap.getVersion(), null, BOM_OPS);

        ResolutionProposal after = reload(blr);
        assertEquals(ProposalStatus.SUPERSEDED, after.getStatus(), "a 110 min re-time is no longer right");
        assertEquals("blr.ops", after.getDecidedBy(), "the decision stays in the history");
        List<ProposalDecision> history = fx.decisionRepository.findByProposalIdOrderByIdAsc(blr.getId());
        assertEquals(List.of(ProposalStatus.ACCEPTED, ProposalStatus.SUPERSEDED),
                history.stream().map(ProposalDecision::getDecision).toList());
        assertEquals("SYSTEM", history.get(1).getActor());
        OperationalEvent superseded = fx.events(EventTypes.DECISION_SUPERSEDED).get(0);
        assertTrue(superseded.getAudience().containsAll(Set.of("BLR", "DEL")));
    }

    @Test
    void anAcceptedDownstreamDecisionThatIsStillValidIsKept() {
        ResolutionProposal blrRebook = pending("BLR", ProposalActionType.PASSENGER_REBOOKING);
        fx.decisions.accept(blrRebook.getId(), blrRebook.getVersion(), null, BLR_OPS);
        // BOM re-times with the same 120 min: the connection is still missed, rebooking still right.
        ResolutionProposal retime = pending("BOM", ProposalActionType.DELAY_ADJUSTMENT);
        fx.decisions.accept(retime.getId(), retime.getVersion(), null, BOM_OPS);
        assertEquals(ProposalStatus.ACCEPTED, reload(blrRebook).getStatus());
    }

    @Test
    void aRejectionNeedsAReasonAndStaysInTheHistory() {
        ResolutionProposal swap = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        assertThrows(InvalidRequestParameterException.class,
                () -> fx.decisions.reject(swap.getId(), swap.getVersion(), " ", BOM_OPS));
        ResolutionProposal rejected = fx.decisions.reject(swap.getId(), swap.getVersion(), "VT-XXX needed for CCU", BOM_OPS);
        assertEquals(ProposalStatus.REJECTED, rejected.getStatus());
        assertEquals("VT-XXX needed for CCU", rejected.getDecisionReason());
        assertEquals(1, fx.disruption(id).getRejectionCount());
        OperationalEvent event = fx.events(EventTypes.PROPOSAL_REJECTED).get(0);
        assertTrue(event.getAudience().containsAll(Set.of("BOM", "BLR", "DEL")), "downstream sees rejections");
        // Regenerating does not bring the rejected action back.
        fx.workflow.refreshAirportIsolated(id, "BOM", "bom.ops");
        assertEquals(1, fx.proposals(id, "BOM").stream()
                .filter(p -> p.getActionType() == ProposalActionType.AIRCRAFT_SWAP).count());
        // The other alternative is untouched.
        assertEquals(ProposalStatus.PENDING, pending("BOM", ProposalActionType.DELAY_ADJUSTMENT).getStatus());
    }

    // ── D. Authorization ────────────────────────────────────────────────────

    @Test
    void operatorsCannotDecideOtherAirportsProposals() {
        ResolutionProposal bom = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        ResolutionProposal blr = pending("BLR", ProposalActionType.DELAY_ADJUSTMENT);
        // BLR sees the disruption but may not decide BOM's proposal.
        assertThrows(AccessForbiddenException.class, () -> fx.decisions.accept(bom.getId(), 0L, null, BLR_OPS));
        assertThrows(AccessForbiddenException.class, () -> fx.decisions.accept(blr.getId(), 0L, null, DEL_OPS));
        assertThrows(AccessForbiddenException.class, () -> fx.decisions.accept(bom.getId(), 0L, null, BOM_VIEWER));
        // CCU is not involved at all: the proposal does not exist for it.
        assertThrows(ResourceNotFoundException.class, () -> fx.decisions.accept(bom.getId(), 0L, null, CCU_OPS));
        assertThrows(ResourceNotFoundException.class, () -> fx.decisions.accept(999_999L, 0L, null, BOM_OPS));
        assertEquals(ProposalStatus.PENDING, reload(bom).getStatus());
        assertTrue(fx.decisionRepository.findByDisruptionIdOrderByIdAsc(id).isEmpty());
    }

    @Test
    void aMultiAirportControllerDecidesEachAirportSeparately() {
        AuthenticatedUser network = NetworkFixture.controller("network.ops", "BOM", "BLR", "DEL");
        ResolutionProposal retime = pending("BOM", ProposalActionType.DELAY_ADJUSTMENT);
        fx.decisions.accept(retime.getId(), retime.getVersion(), null, network);
        ResolutionProposal blr = pending("BLR", ProposalActionType.DELAY_ADJUSTMENT);
        assertEquals(ProposalStatus.PENDING, blr.getStatus(), "still needs its own decision");
        fx.decisions.accept(blr.getId(), blr.getVersion(), null, network);
        assertEquals(ProposalStatus.ACCEPTED, reload(blr).getStatus());
    }

    // ── E. Concurrency and stale proposals ──────────────────────────────────

    @Test
    void aSecondDecisionOnTheSameVersionIsAConflict() {
        ResolutionProposal swap = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        fx.decisions.accept(swap.getId(), 0L, null, BOM_OPS);
        StateConflictException again = assertThrows(StateConflictException.class,
                () -> fx.decisions.accept(swap.getId(), 0L, null, BOM_OPS));
        assertEquals("version_conflict", again.code());
        assertEquals("bom.ops", again.details().get("decided_by"));
        StateConflictException reject = assertThrows(StateConflictException.class,
                () -> fx.decisions.reject(swap.getId(), 1L, "too late", BOM_OPS));
        assertEquals("invalid_state", reject.code());
        assertThrows(InvalidRequestParameterException.class, () -> fx.decisions.accept(swap.getId(), null, null, BOM_OPS));
    }

    @Test
    void twoSimultaneousApprovalsProduceExactlyOneDecision() throws Exception {
        ResolutionProposal swap = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        AuthenticatedUser second = NetworkFixture.controller("bom.ops2", "BOM");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> results = new ArrayList<>();
        for (AuthenticatedUser user : List.of(BOM_OPS, second)) {
            Callable<Object> call = () -> {
                start.await();
                try {
                    return fx.decisions.accept(swap.getId(), 0L, null, user);
                } catch (StateConflictException e) {
                    return e;
                }
            };
            results.add(pool.submit(call));
        }
        start.countDown();
        int accepted = 0;
        int conflicts = 0;
        for (Future<Object> result : results) {
            Object value = result.get(20, TimeUnit.SECONDS);
            if (value instanceof ResolutionProposal) {
                accepted++;
            } else {
                conflicts++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, accepted);
        assertEquals(1, conflicts);
        assertEquals(1, fx.decisionRepository.findByProposalIdOrderByIdAsc(swap.getId()).size());
        assertEquals(1, fx.events(EventTypes.PROPOSAL_ACCEPTED).size());
    }

    @Test
    void conflictingAlternativesCannotBothBeAccepted() throws Exception {
        ResolutionProposal swap = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        ResolutionProposal retime = pending("BOM", ProposalActionType.DELAY_ADJUSTMENT);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Object> a = pool.submit(() -> {
            start.await();
            try {
                return fx.decisions.accept(swap.getId(), 0L, null, BOM_OPS);
            } catch (StateConflictException e) {
                return e;
            }
        });
        Future<Object> b = pool.submit(() -> {
            start.await();
            try {
                return fx.decisions.accept(retime.getId(), 0L, null, NetworkFixture.controller("bom.ops2", "BOM"));
            } catch (StateConflictException e) {
                return e;
            }
        });
        start.countDown();
        Object first = a.get(20, TimeUnit.SECONDS);
        Object second = b.get(20, TimeUnit.SECONDS);
        pool.shutdownNow();
        long acceptedCount = fx.proposals(id, "BOM").stream().filter(p -> p.getStatus() == ProposalStatus.ACCEPTED).count();
        assertEquals(1, acceptedCount, "the first decision supersedes the alternative; the second is refused");
        assertTrue(first instanceof StateConflictException || second instanceof StateConflictException);
    }

    @Test
    void aProposalBasedOnOutdatedAssumptionsCannotBeApproved() {
        ResolutionProposal blr = pending("BLR", ProposalActionType.DELAY_ADJUSTMENT);
        // An upstream decision is recorded but BLR has not been re-evaluated yet (e.g. a crash in between).
        ResolutionProposal retime = pending("BOM", ProposalActionType.DELAY_ADJUSTMENT);
        retime.setStatus(ProposalStatus.ACCEPTED);
        retime.setDecidedBy("bom.ops");
        retime.setDecidedAt(fx.clock.instant());

        StateConflictException stale = assertThrows(StateConflictException.class,
                () -> fx.decisions.accept(blr.getId(), blr.getVersion(), null, BLR_OPS));
        assertEquals("stale_proposal", stale.code());
        assertEquals(ProposalStatus.SUPERSEDED, reload(blr).getStatus());
        // A fresh proposal for the current assumptions replaced it.
        ResolutionProposal fresh = pending("BLR", ProposalActionType.DELAY_ADJUSTMENT);
        assertEquals(1, fresh.getUpstreamDecisions().size());
        fx.decisions.accept(fresh.getId(), fresh.getVersion(), null, BLR_OPS);
    }

    @Test
    void decisionsOnAResolvedDisruptionAreRefused() {
        ResolutionProposal swap = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        fx.workflow.resolve(id, null, BOM_OPS);
        StateConflictException e = assertThrows(StateConflictException.class,
                () -> fx.decisions.accept(swap.getId(), reload(swap).getVersion(), null, BOM_OPS));
        assertEquals("invalid_state", e.code());
    }

    // ── Execution ───────────────────────────────────────────────────────────

    @Test
    void acceptingNeverExecutesAndApplyingNeedsAnAcceptedExecutableProposal() {
        ResolutionProposal retime = pending("BOM", ProposalActionType.DELAY_ADJUSTMENT);
        StateConflictException notAccepted = assertThrows(StateConflictException.class,
                () -> fx.decisions.execute(retime.getId(), 0L, BOM_OPS));
        assertEquals("invalid_state", notAccepted.code());

        ResolutionProposal accepted = fx.decisions.accept(retime.getId(), 0L, null, BOM_OPS);
        assertEquals(0, fx.f("AI101").getDelayMinutes().intValue(), "accepted is not executed");
        assertNotNull(accepted);

        ResolutionProposal executed = fx.decisions.execute(retime.getId(), 1L, BOM_OPS);
        assertEquals(ProposalStatus.EXECUTED, executed.getStatus());
        assertEquals("bom.ops", executed.getExecutedBy());
        assertEquals(120, fx.f("AI101").getDelayMinutes());
        assertEquals(FlightInstanceStatus.DELAYED, fx.f("AI101").getStatus());
        assertEquals(NetworkFixture.at("05:00"), fx.f("AI101").getEstimatedDeparture());
        assertEquals(1L, fx.f("AI101").getVersion());
        OperationalEvent event = fx.events(EventTypes.PROPOSAL_EXECUTED).get(0);
        assertTrue(event.getAudience().containsAll(Set.of("BOM", "BLR", "DEL")));
        // BLR's assumptions did not change (the same 120 min): its pending proposal stays valid.
        assertEquals(ProposalStatus.PENDING, pending("BLR", ProposalActionType.DELAY_ADJUSTMENT).getStatus());
    }

    @Test
    void advisoryProposalsCannotBeExecuted() {
        ResolutionProposal rebook = pending("BLR", ProposalActionType.PASSENGER_REBOOKING);
        fx.decisions.accept(rebook.getId(), 0L, null, BLR_OPS);
        assertThrows(OperationNotAvailableException.class, () -> fx.decisions.execute(rebook.getId(), 1L, BLR_OPS));
    }

    @Test
    void applyingFailsWhenTheFlightChangedSinceTheProposal() {
        ResolutionProposal retime = pending("BOM", ProposalActionType.DELAY_ADJUSTMENT);
        fx.decisions.accept(retime.getId(), 0L, null, BOM_OPS);
        // Someone else changes AI101 (e.g. live data) after the proposal was generated.
        fx.f("AI101").setDelayMinutes(30);
        fx.flightRepository.save(fx.f("AI101"));
        StateConflictException e = assertThrows(StateConflictException.class,
                () -> fx.decisions.execute(retime.getId(), 1L, BOM_OPS));
        assertEquals("flight_changed", e.code());
        assertEquals(30, fx.f("AI101").getDelayMinutes().intValue(), "the newer state is not overwritten");
        assertEquals(ProposalStatus.SUPERSEDED, reload(retime).getStatus());
    }

    @Test
    void applyingASwapExchangesTheAircraftAndRewiresTheRotation() {
        ResolutionProposal swap = pending("BOM", ProposalActionType.AIRCRAFT_SWAP);
        fx.decisions.accept(swap.getId(), 0L, null, BOM_OPS);
        fx.decisions.execute(swap.getId(), 1L, BOM_OPS);

        assertEquals("VT-XXX", fx.f("AI101").getAircraft().getRegistration());
        // AI101's rotation continues with VT-XXX.
        assertEquals("VT-XXX", fx.f("AI102").getAircraft().getRegistration());
        assertEquals("VT-XXX", fx.f("AI103").getAircraft().getRegistration());
        assertEquals("VT-AAA", fx.f("AI201").getAircraft().getRegistration());
        assertEquals(0, fx.f("AI101").getDelayMinutes());
        assertEquals(0, fx.f("AI201").getDelayMinutes());
        // The rotation between AI101 and AI102 is unchanged; the flights now share VT-XXX.
        assertTrue(fx.dependencyRepository.findActiveOutgoing(List.of(fx.id("AI101"))).stream()
                .anyMatch(d -> d.getDependencyType() == DependencyType.AIRCRAFT_ROTATION
                        && d.getTargetFlight().getFlightId().equals(fx.id("AI102"))));
        assertEquals(ProposalStatus.EXECUTED, reload(swap).getStatus());
        assertEquals(0, record("AI102").getExpectedDelayMinutes());
    }

    @Test
    void aSwapRewiresTheRotationEdgesIntoBothFlights() {
        // Previous legs: VT-AAA arrives on AI100 before AI101, VT-XXX on AI200 before AI201.
        var ai100 = fx.flight("AI100", "DEL", "BOM", "00:30", "02:20", "VT-AAA");
        var ai200 = fx.flight("AI200", "BLR", "BOM", "00:40", "02:30", "VT-XXX");
        FlightDependency intoAi101 = fx.rotation(ai100, fx.f("AI101"), 35);
        FlightDependency intoAi201 = fx.rotation(ai200, fx.f("AI201"), 35);
        long second = fx.workflow.report(new ReportCommand(fx.id("AI101"), DisruptionType.AIRCRAFT_UNAVAILABLE, 120,
                null, null, "swap-rewire"), BOM_OPS).disruption().getId();
        ResolutionProposal swap = fx.proposals(second, "BOM", ProposalStatus.PENDING).stream()
                .filter(p -> p.getActionType() == ProposalActionType.AIRCRAFT_SWAP).findFirst().orElseThrow();
        fx.decisions.accept(swap.getId(), 0L, null, BOM_OPS);
        fx.decisions.execute(swap.getId(), 1L, BOM_OPS);

        assertFalse(intoAi101.getActive());
        assertFalse(intoAi201.getActive());
        assertTrue(fx.dependencyRepository.findActiveIncoming(List.of(fx.id("AI201"))).stream()
                .anyMatch(d -> d.getSourceFlight().getFlightId().equals(ai100.getFlightId())), "VT-AAA goes on to AI201");
        assertTrue(fx.dependencyRepository.findActiveIncoming(List.of(fx.id("AI101"))).stream()
                .anyMatch(d -> d.getSourceFlight().getFlightId().equals(ai200.getFlightId())), "VT-XXX goes on to AI101");
    }

    private ResolutionProposal pending0(String airport, ProposalActionType type) {
        return fx.proposals(id, airport).stream().filter(p -> p.getActionType() == type).findFirst().orElseThrow();
    }

    private com.aerosync.model.DisruptionAirport airport(String code) {
        return fx.airports(id).stream().filter(a -> a.getAirportCode().equals(code)).findFirst().orElseThrow();
    }

    private com.aerosync.model.DisruptionPropagation record(String number) {
        return fx.propagations(id).stream().filter(r -> r.getFlightNumber().equals(number)).findFirst().orElseThrow();
    }
}
