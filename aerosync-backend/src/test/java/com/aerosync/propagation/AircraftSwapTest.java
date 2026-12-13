package com.aerosync.propagation;

import com.aerosync.events.EventTypes;
import com.aerosync.exception.StateConflictException;
import com.aerosync.model.AircraftStatus;
import com.aerosync.model.DependencyType;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.FlightDependency;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.FlightInstanceStatus;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.DisruptionWorkflowService.ReportCommand;
import com.aerosync.propagation.ProposalEngine.ProposalContext;
import com.aerosync.propagation.ProposalEngine.ProposalDraft;
import com.aerosync.security.AuthenticatedUser;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.aerosync.propagation.NetworkFixture.BOM_OPS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Aircraft swaps: candidate constraints, network-wide simulation and ranking
 * (generation), and re-validation, full rotation exchange and audit
 * (execution). In-memory network; the transactional rollback on a failing
 * write is covered by {@code AircraftSwapRollbackIntegrationTest}.
 */
class AircraftSwapTest {

    private final NetworkFixture fx = new NetworkFixture().withDefaultNetwork();

    // ── Generation ──────────────────────────────────────────────────────────

    private Optional<ProposalDraft> swapAt(String airport, String flight, int hop, int delay,
                                           ProposalEngine.SwapCandidateFinder finder, DecisionEffects effects) {
        PropagationPlanner.Plan plan = PropagationPlanner.plan(fx.snapshot("AI101"), delay, fx.settings, effects,
                fx.network);
        return ProposalEngine.generate(new ProposalContext(1L, DisruptionType.AIRCRAFT_FAULT, airport, hop, plan,
                        effects, List.of(), Set.of(), Set.of(), fx.settings, finder, fx.network)).stream()
                .filter(d -> d.actionType() == ProposalActionType.AIRCRAFT_SWAP)
                .filter(d -> d.plannedChanges().get("flight_id").equals(fx.id(flight).toString()))
                .findFirst();
    }

    private Optional<ProposalDraft> swapAtBom() {
        return swapAt("BOM", "AI101", 0, 120, fx.swapFinder, DecisionEffects.none());
    }

    private static Map<String, Object> constraint(ProposalDraft draft, String name) {
        return draft.constraints().stream().filter(c -> name.equals(c.get("name"))).findFirst()
                .orElseThrow(() -> new AssertionError("no constraint " + name + " in " + draft.constraints()));
    }

    @Test
    void aValidSwapIsJudgedOnTheWholeNetwork() {
        ProposalDraft swap = swapAtBom().orElseThrow();
        // Before: AI101 120, AI102 110, AI103 100, AI104 75 (4 hops simulated), AI201 0. After: nothing late.
        assertEquals(405, swap.expectedImpact().get("network_delay_minutes_before"));
        assertEquals(0, swap.expectedImpact().get("network_delay_minutes_after"));
        assertEquals(405, swap.expectedImpact().get("network_delay_minutes_saved"));
        assertEquals("OK", constraint(swap, "Network effect").get("status"));
        assertEquals("OK", constraint(swap, "Aircraft status").get("status"));
        assertEquals("Both aircraft are operated by AI", constraint(swap, "Operator").get("detail"));
    }

    @Test
    void whatTheRepositoryCannotVerifyIsReportedAsUnknown() {
        ProposalDraft swap = swapAtBom().orElseThrow();
        // VT-XXX has no recorded leg: only its aircraft record places it at BOM.
        assertEquals("UNKNOWN", constraint(swap, "Availability").get("status"));
        assertTrue(((String) constraint(swap, "Availability").get("detail")).contains("not a live position"));
        assertEquals("UNKNOWN", constraint(swap, "Planned maintenance").get("status"));
        assertEquals("UNKNOWN", constraint(swap, "Cabin configuration").get("status"));
        assertEquals("AIRCRAFT_RECORD", swap.plannedChanges().get("partner_availability_evidence"));
    }

    @Test
    void aWrongAircraftTypeIsNotSwapped() {
        fx.aircraftByReg.get("VT-XXX").setAircraftType("B738");
        assertTrue(swapAtBom().isEmpty());
    }

    @Test
    void anExplicitlyCompatibleTypeIsSwappedAndSaidSo() {
        fx.aircraftByReg.get("VT-XXX").setAircraftType("A20N");
        assertTrue(swapAtBom().isEmpty(), "not interchangeable unless configured");
        ProposalDraft swap = swapAt("BOM", "AI101", 0, 120,
                new JpaSwapCandidateFinder(fx.flightRepository, SwapRules.parse("A320|A20N")), DecisionEffects.none())
                .orElseThrow();
        assertTrue(((String) constraint(swap, "Aircraft type").get("detail")).contains("configured as interchangeable"));
    }

    @Test
    void anAircraftInMaintenanceOrGroundedIsNotAPartner() {
        for (AircraftStatus status : List.of(AircraftStatus.MAINTENANCE, AircraftStatus.GROUNDED, AircraftStatus.RETIRED)) {
            fx.aircraftByReg.get("VT-XXX").setStatus(status);
            assertTrue(swapAtBom().isEmpty(), status.name());
        }
    }

    @Test
    void anAircraftOfAnotherOperatorIsNotAPartner() {
        fx.aircraftByReg.get("VT-XXX").setOperatingAirline("6E");
        assertTrue(swapAtBom().isEmpty());
    }

    @Test
    void anAircraftThatLeavesTheAirportBeforeItIsNeededIsNotAPartner() {
        // VT-XXX already left BOM for CCU at 02:30: its leg before AI201 ends at CCU, so it is not at BOM for
        // AI101 even though AI201 is scheduled from BOM (the schedule alone is no proof of presence).
        fx.flight("AI209", "BOM", "CCU", "02:30", "05:00", "VT-XXX");
        assertTrue(swapAtBom().isEmpty());
    }

    @Test
    void anAircraftWhoseInboundIsCancelledOrDivertedIsNotAPartner() {
        FlightInstance inbound = fx.flight("AI200", "BLR", "BOM", "00:40", "02:00", "VT-XXX");
        assertTrue(swapAtBom().isPresent(), "inbound scheduled to arrive in time");
        inbound.setStatus(FlightInstanceStatus.CANCELLED);
        assertTrue(swapAtBom().isEmpty(), "cancelled inbound: VT-XXX is not coming");
        inbound.setStatus(FlightInstanceStatus.DIVERTED);
        assertTrue(swapAtBom().isEmpty(), "diverted inbound: VT-XXX is elsewhere");
    }

    @Test
    void theInboundArrivalPlusTurnaroundDecidesWhenThePartnerCanLeave() {
        // VT-XXX lands at 03:30 (scheduled, not yet arrived): ready at 04:05, AI101 leaves 65 min late.
        fx.flight("AI200", "BLR", "BOM", "02:00", "03:30", "VT-XXX");
        ProposalDraft swap = swapAtBom().orElseThrow();
        assertEquals(65, swap.expectedImpact().get("flight_delay_minutes_after"));
        assertEquals("ESTIMATE", constraint(swap, "Availability").get("status"));
        assertEquals("EXPECTED", swap.plannedChanges().get("partner_availability_evidence"));
    }

    @Test
    void aRecordedArrivalIsTheStrongestEvidence() {
        FlightInstance inbound = fx.flight("AI200", "BLR", "BOM", "00:40", "02:00", "VT-XXX");
        inbound.setStatus(FlightInstanceStatus.ARRIVED);
        inbound.setActualArrival(Instant.parse("2026-11-12T02:40:00Z"));
        ProposalDraft swap = swapAtBom().orElseThrow();
        assertEquals("OK", constraint(swap, "Availability").get("status"));
        // Actual 02:40 + 35 min = 03:15.
        assertEquals(15, swap.expectedImpact().get("flight_delay_minutes_after"));
    }

    @Test
    void aSwapThatImprovesTheFlightButWorsensTheNetworkIsRejected() {
        // AI201 leaves at 03:10 and starts a tight rotation (no slack). The faulty VT-AAA (ready 05:00) would make
        // AI101 punctual but push 145 min of delay through four flights: 580 min instead of 405.
        FlightInstance ai201 = fx.f("AI201");
        ai201.getSchedule().setScheduledDeparture(NetworkFixture.at("03:10"));
        ai201.getSchedule().setScheduledArrival(NetworkFixture.at("05:40"));
        FlightInstance ai203 = fx.flight("AI203", "CCU", "MAA", "06:15", "08:15", "VT-XXX");
        FlightInstance ai204 = fx.flight("AI204", "MAA", "HYD", "08:50", "10:00", "VT-XXX");
        FlightInstance ai205 = fx.flight("AI205", "HYD", "DEL", "10:35", "12:30", "VT-XXX");
        fx.rotation(ai201, ai203, 35);
        fx.rotation(ai203, ai204, 35);
        fx.rotation(ai204, ai205, 35);
        assertTrue(swapAtBom().isEmpty(), "580 min of network delay after the swap vs 405 without it");
    }

    @Test
    void aSwapThatOnlyMovesTheDelayIsRejectedEvenWithoutDownstreamFlights() {
        fx.dependencyRepository.findAll().forEach(d -> d.setActive(false));
        fx.f("AI201").getSchedule().setScheduledDeparture(NetworkFixture.at("03:10"));
        // 120 min on AI101 would become 145 min on AI201.
        assertTrue(swapAtBom().isEmpty());
    }

    @Test
    void aSwapThatProtectsTheLateAircraftsRotationCanBeWorthMovingSomeDelay() {
        // Same 03:10 partner, but AI101's aircraft carries its delay through AI102-AI104 while AI201 has nothing
        // after it: 145 min on AI201 instead of 405 min across the network.
        fx.f("AI201").getSchedule().setScheduledDeparture(NetworkFixture.at("03:10"));
        ProposalDraft swap = swapAtBom().orElseThrow();
        assertEquals(145, swap.expectedImpact().get("swap_flight_delay_minutes_after"));
        assertEquals(405, swap.expectedImpact().get("network_delay_minutes_before"));
        assertEquals(145, swap.expectedImpact().get("network_delay_minutes_after"));
        assertTrue(swap.tradeOffs().stream().anyMatch(t -> t.startsWith("AI201 departs 145 min late")));
    }

    @Test
    void candidatesAreRankedByTheirNetworkEffect() {
        // VT-YYY (on the ground at BOM) next flies AI206 at 05:00: taking it would move 35 min to AI206.
        fx.aircraft("VT-YYY", "A320", "BOM");
        fx.flight("AI206", "BOM", "DEL", "05:00", "07:00", "VT-YYY");
        ProposalDraft swap = swapAtBom().orElseThrow();
        assertEquals("VT-XXX", swap.plannedChanges().get("registration_to"), "0 min after the swap beats 35 min");
        assertEquals(2, swap.expectedImpact().get("swap_candidates_evaluated"));
    }

    @Test
    void aSwapDoesNotRemoveACrewConstraint() {
        // At BLR, AI102 waits for its aircraft (110 min) and for a crew from AI101 (95 min). VT-YYY is free at BLR.
        fx.aircraft("VT-YYY", "A320", "BLR");
        fx.flight("AI303", "BLR", "HYD", "07:00", "08:20", "VT-YYY");
        ProposalDraft free = swapAt("BLR", "AI102", 1, 120, fx.swapFinder, DecisionEffects.none()).orElseThrow();
        assertEquals(0, free.expectedImpact().get("flight_delay_minutes_after"));

        fx.crew(fx.f("AI101"), fx.f("AI102"), 20);   // 45 min gap - 20 = 25 min slack: 95 min
        // With the swap AI102 still waits 95 min for its crew and AI303 leaves 55 min late: 295 > 285 min.
        assertTrue(swapAt("BLR", "AI102", 1, 120, fx.swapFinder, DecisionEffects.none()).isEmpty());
    }

    @Test
    void anAircraftAlreadyPromisedToAnAcceptedSwapIsNotOfferedAgain() {
        ResolutionProposal other = ResolutionProposal.builder().id(99L).airportCode("BOM").hop(0)
                .actionType(ProposalActionType.AIRCRAFT_SWAP).status(ProposalStatus.ACCEPTED)
                .decidedAt(Instant.parse("2026-11-12T01:00:00Z"))
                .plannedChanges(new LinkedHashMap<>(Map.of("kind", "AIRCRAFT_SWAP",
                        "flight_id", java.util.UUID.randomUUID().toString(),
                        "swap_flight_id", java.util.UUID.randomUUID().toString(),
                        "aircraft_id_from", java.util.UUID.randomUUID().toString(),
                        "aircraft_id_to", fx.aircraftByReg.get("VT-XXX").getAircraftId().toString(),
                        "flight_delay_after", 0, "swap_flight_delay_after", 0)))
                .build();
        assertTrue(swapAt("BOM", "AI101", 0, 120, fx.swapFinder, DecisionEffects.from(List.of(other))).isEmpty());
    }

    @Test
    void noSwapIsProposedWhenItsNetworkEffectCannotBeComputed() {
        PropagationPlanner.Plan plan = PropagationPlanner.plan(fx.snapshot("AI101"), 120, fx.settings,
                DecisionEffects.none(), fx.network);
        List<ProposalDraft> drafts = ProposalEngine.generate(new ProposalContext(1L, DisruptionType.AIRCRAFT_FAULT,
                "BOM", 0, plan, DecisionEffects.none(), List.of(), Set.of(), Set.of(), fx.settings, fx.swapFinder,
                null));
        assertTrue(drafts.stream().noneMatch(d -> d.actionType() == ProposalActionType.AIRCRAFT_SWAP));
    }

    // ── Execution ───────────────────────────────────────────────────────────

    private long report(String key) {
        return fx.workflow.report(new ReportCommand(fx.id("AI101"), DisruptionType.AIRCRAFT_FAULT, 120, null, null,
                key), BOM_OPS).disruption().getId();
    }

    private ResolutionProposal acceptedSwap(long disruptionId) {
        ResolutionProposal swap = fx.proposals(disruptionId, "BOM", ProposalStatus.PENDING).stream()
                .filter(p -> p.getActionType() == ProposalActionType.AIRCRAFT_SWAP).findFirst()
                .orElseThrow(() -> new AssertionError("no swap proposed"));
        return fx.decisions.accept(swap.getId(), swap.getVersion(), null, BOM_OPS);
    }

    private ResolutionProposal reload(ResolutionProposal proposal) {
        return fx.proposalRepository.findById(proposal.getId()).orElseThrow();
    }

    private void assertNothingSwapped() {
        for (String number : List.of("AI101", "AI102", "AI103", "AI104")) {
            assertEquals("VT-AAA", fx.f(number).getAircraft().getRegistration(), number);
        }
        assertEquals("VT-XXX", fx.f("AI201").getAircraft().getRegistration());
        assertEquals(0, fx.f("AI101").getDelayMinutes().intValue());
        assertEquals(0, fx.f("AI201").getDelayMinutes().intValue());
        assertTrue(fx.events(EventTypes.PROPOSAL_EXECUTED).isEmpty());
    }

    @Test
    void theWholeRemainingRotationIsExchangedAndRelabelled() {
        // Legs three days later are exchanged too: no aircraft is left with half of the other's rotation.
        FlightInstance laterA = fx.flight("AI105", "MAA", "BOM", "15:00", "17:00", "VT-AAA");
        laterA.getSchedule().setScheduledDeparture(laterA.getSchedule().getScheduledDeparture().plus(Duration.ofDays(3)));
        FlightInstance laterX = fx.flight("AI209", "CCU", "BOM", "15:00", "17:30", "VT-XXX");
        laterX.getSchedule().setScheduledDeparture(laterX.getSchedule().getScheduledDeparture().plus(Duration.ofDays(3)));
        long id = report("swap-full-rotation");
        ResolutionProposal swap = acceptedSwap(id);
        fx.decisions.execute(swap.getId(), swap.getVersion(), BOM_OPS);

        for (String number : List.of("AI101", "AI102", "AI103", "AI104", "AI105")) {
            assertEquals("VT-XXX", fx.f(number).getAircraft().getRegistration(), number);
        }
        assertEquals("VT-AAA", fx.f("AI201").getAircraft().getRegistration());
        assertEquals("VT-AAA", fx.f("AI209").getAircraft().getRegistration());
        FlightDependency rotation = fx.dependencyRepository.findActiveOutgoing(List.of(fx.id("AI101"))).stream()
                .filter(d -> d.getDependencyType() == DependencyType.AIRCRAFT_ROTATION).findFirst().orElseThrow();
        assertEquals("VT-XXX", rotation.getMetadata().get("aircraft_registration"));
        assertEquals(swap.getId(), rotation.getMetadata().get("reassigned_by_proposal"));
        // Audit: the decision history and the event say who applied it and which flights changed.
        assertEquals(ProposalStatus.EXECUTED, reload(swap).getStatus());
        assertEquals("bom.ops", reload(swap).getExecutedBy());
        assertTrue(fx.decisionRepository.findByProposalIdOrderByIdAsc(swap.getId()).stream()
                .anyMatch(d -> d.getDecision() == ProposalStatus.EXECUTED));
        @SuppressWarnings("unchecked")
        List<String> changed = (List<String>) fx.events(EventTypes.PROPOSAL_EXECUTED).get(0).getPayload()
                .get("changed_flight_ids");
        assertTrue(changed.contains(laterA.getFlightId().toString()));
        assertTrue(changed.contains(laterX.getFlightId().toString()));
    }

    @Test
    void theSameSwapCannotBeAppliedTwice() {
        long id = report("swap-twice");
        ResolutionProposal swap = acceptedSwap(id);
        ResolutionProposal executed = fx.decisions.execute(swap.getId(), swap.getVersion(), BOM_OPS);
        StateConflictException again = assertThrows(StateConflictException.class,
                () -> fx.decisions.execute(swap.getId(), executed.getVersion(), BOM_OPS));
        assertEquals("invalid_state", again.code());
        assertEquals(1, fx.events(EventTypes.PROPOSAL_EXECUTED).size());
        assertEquals("VT-XXX", fx.f("AI101").getAircraft().getRegistration(), "not swapped back");
    }

    @Test
    void twoSimultaneousExecutionsApplyTheSwapOnce() throws Exception {
        long id = report("swap-concurrent");
        ResolutionProposal swap = acceptedSwap(id);
        AuthenticatedUser second = NetworkFixture.controller("bom.ops2", "BOM");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> results = new ArrayList<>();
        for (AuthenticatedUser user : List.of(BOM_OPS, second)) {
            Callable<Object> call = () -> {
                start.await();
                try {
                    return fx.decisions.execute(swap.getId(), swap.getVersion(), user);
                } catch (StateConflictException e) {
                    return e;
                }
            };
            results.add(pool.submit(call));
        }
        start.countDown();
        int applied = 0;
        for (Future<Object> result : results) {
            if (result.get(20, TimeUnit.SECONDS) instanceof ResolutionProposal) {
                applied++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, applied);
        assertEquals(1, fx.events(EventTypes.PROPOSAL_EXECUTED).size());
        assertEquals("VT-XXX", fx.f("AI101").getAircraft().getRegistration());
    }

    @Test
    void aPartnerWhoseInboundIsNowLateIsRevalidatedAndNothingIsChanged() {
        FlightInstance inbound = fx.flight("AI200", "BLR", "BOM", "00:40", "02:00", "VT-XXX");
        long id = report("swap-stale-inbound");
        ResolutionProposal swap = acceptedSwap(id);
        assertEquals(0, swap.getPlannedChanges().get("flight_delay_after"));
        // After the approval VT-XXX's inbound is delayed 90 min (no flight of the proposal changes version).
        inbound.setDelayMinutes(90);
        StateConflictException e = assertThrows(StateConflictException.class,
                () -> fx.decisions.execute(swap.getId(), swap.getVersion(), BOM_OPS));
        assertEquals("flight_changed", e.code());
        assertTrue(e.getMessage().contains("VT-XXX is now ready at 04:05 UTC"), e.getMessage());
        assertEquals(ProposalStatus.SUPERSEDED, reload(swap).getStatus());
        assertNothingSwapped();
    }

    @Test
    void aPartnerAircraftThatBecameUnavailableIsNotUsed() {
        long id = report("swap-maintenance");
        ResolutionProposal swap = acceptedSwap(id);
        fx.aircraftByReg.get("VT-XXX").setStatus(AircraftStatus.MAINTENANCE);
        StateConflictException e = assertThrows(StateConflictException.class,
                () -> fx.decisions.execute(swap.getId(), swap.getVersion(), BOM_OPS));
        assertTrue(e.getMessage().contains("VT-XXX is now MAINTENANCE"), e.getMessage());
        assertNothingSwapped();
    }

    @Test
    void aRotationLegThatAlreadyStartedBlocksTheWholeSwap() {
        long id = report("swap-departed-leg");
        ResolutionProposal swap = acceptedSwap(id);
        // AI104 (hop 3, outside the propagation) is somehow already gone: nothing may be half-exchanged.
        fx.f("AI104").setStatus(FlightInstanceStatus.DEPARTED);
        StateConflictException e = assertThrows(StateConflictException.class,
                () -> fx.decisions.execute(swap.getId(), swap.getVersion(), BOM_OPS));
        assertTrue(e.getMessage().contains("AI104 of VT-AAA is DEPARTED"), e.getMessage());
        assertEquals("VT-AAA", fx.f("AI104").getAircraft().getRegistration());
        assertNothingSwapped();
    }

    @Test
    void acceptingASwapNeverAppliesIt() {
        long id = report("swap-accept-only");
        ResolutionProposal swap = acceptedSwap(id);
        assertEquals(ProposalStatus.ACCEPTED, swap.getStatus());
        assertNothingSwapped();
        assertFalse(fx.events(EventTypes.PROPOSAL_ACCEPTED).isEmpty());
    }
}
