package com.aerosync.propagation;

import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.ProposalEngine.ProposalContext;
import com.aerosync.propagation.ProposalEngine.ProposalDraft;
import com.aerosync.propagation.ProposalEngine.UpstreamDecision;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Airport-specific proposals generated from the propagation plan. */
class ProposalEngineTest {

    private final NetworkFixture fx = new NetworkFixture().withDefaultNetwork();

    private List<ProposalDraft> generate(DisruptionType type, int delay, String airport, int hop,
                                         DecisionEffects effects, List<UpstreamDecision> upstream,
                                         Set<UUID> decided, Set<String> rejected) {
        PropagationPlanner.Plan plan = PropagationPlanner.plan(fx.snapshot("AI101"), delay, fx.settings, effects,
                fx.network);
        return ProposalEngine.generate(new ProposalContext(1L, type, airport, hop, plan, effects, upstream, decided,
                rejected, fx.settings, fx.swapFinder, fx.network));
    }

    private List<ProposalDraft> generate(DisruptionType type, int delay, String airport, int hop) {
        return generate(type, delay, airport, hop, DecisionEffects.none(), List.of(), Set.of(), Set.of());
    }

    private static List<ProposalActionType> types(List<ProposalDraft> drafts) {
        return drafts.stream().map(ProposalDraft::actionType).toList();
    }

    @Test
    void anAircraftFaultAtTheOriginGetsARetimeAndAFreeAircraftSwap() {
        List<ProposalDraft> bom = generate(DisruptionType.AIRCRAFT_FAULT, 120, "BOM", 0);
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT, ProposalActionType.AIRCRAFT_SWAP), types(bom));

        ProposalDraft retime = bom.get(0);
        assertEquals("Re-time AI101 to 10:30 (+120 min)", retime.title());
        assertEquals("RETIME:" + fx.id("AI101") + ":120", retime.actionKey());
        assertTrue(retime.executable());
        assertEquals(2, retime.expectedImpact().get("downstream_flights_delayed"));

        ProposalDraft swap = bom.get(1);
        assertEquals("Swap VT-AAA on AI101 with VT-XXX from AI201", swap.title());
        assertEquals(0, swap.expectedImpact().get("flight_delay_minutes_after"));
        // VT-AAA ready at 05:00 + 35 min turnaround < AI201's 06:30 departure: no delay moves to AI201.
        assertEquals(0, swap.expectedImpact().get("swap_flight_delay_minutes_after"));
        assertEquals(120, swap.expectedImpact().get("delay_minutes_saved"));
        assertEquals(List.of(fx.id("AI101").toString(), fx.id("AI201").toString()), swap.affectedFlightIds());
        assertEquals(fx.aircraftByReg.get("VT-XXX").getAircraftId().toString(), swap.plannedChanges().get("aircraft_id_to"));
        assertTrue(swap.executable());
    }

    @Test
    void weatherIsNotFixedByASwap() {
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT), types(generate(DisruptionType.WEATHER_DELAY, 120, "BOM", 0)));
    }

    @Test
    void noSwapWhenNoAircraftOfTheSameTypeIsAvailable() {
        fx.aircraftByReg.get("VT-XXX").setAircraftType("B737");
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT), types(generate(DisruptionType.AIRCRAFT_FAULT, 120, "BOM", 0)));
    }

    @Test
    void aSwapThatOnlyMovesTheDelayIsNotProposed() {
        // The partner leaves 10 minutes after AI101: the faulty aircraft would delay it by more than it saves.
        // (Swaps are judged on the simulated network; with AI101's rotation recorded, protecting AI102-AI104 is
        // worth moving the delay: see AircraftSwapTest. Here AI101 has no recorded dependants.)
        fx.dependencyRepository.findAll().forEach(d -> d.setActive(false));
        fx.f("AI201").getSchedule().setScheduledDeparture(NetworkFixture.at("03:10"));
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT), types(generate(DisruptionType.AIRCRAFT_FAULT, 120, "BOM", 0)));
    }

    @Test
    void theFirstConnectedAirportGetsItsOwnProposals() {
        List<ProposalDraft> blr = generate(DisruptionType.AIRCRAFT_FAULT, 120, "BLR", 1);
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT, ProposalActionType.PASSENGER_REBOOKING), types(blr));
        assertEquals("Re-time AI102 to 12:50 (+110 min)", blr.get(0).title());
        assertTrue(blr.get(0).reason().contains("waits for its aircraft from AI101 (hop 1)"));
        ProposalDraft rebook = blr.get(1);
        assertFalse(rebook.executable(), "no passenger records: advisory");
        assertEquals("Rebook 42 connecting passengers from AI101 off AI301", rebook.title());
        assertEquals("NOT_AVAILABLE", rebook.constraints().get(0).get("status"));
    }

    @Test
    void theSecondConnectedAirportGetsItsOwnProposals() {
        List<ProposalDraft> del = generate(DisruptionType.AIRCRAFT_FAULT, 120, "DEL", 2);
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT), types(del));
        assertEquals("Re-time AI103 to 16:10 (+100 min)", del.get(0).title());
    }

    @Test
    void aShortConnectionShortfallCanBeHeld() {
        List<ProposalDraft> blr = generate(DisruptionType.AIRCRAFT_FAULT, 20, "BLR", 1);
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT, ProposalActionType.CONNECTION_HOLD,
                ProposalActionType.PASSENGER_REBOOKING), types(blr));
        ProposalDraft hold = blr.get(1);
        assertEquals("Hold AI301 15 min for connecting passengers from AI101", hold.title());
        assertTrue(hold.executable());
        assertEquals("DELAY", hold.plannedChanges().get("kind"));
        assertEquals(fx.id("AI101").toString(), hold.plannedChanges().get("inbound_flight_id"));
    }

    @Test
    void aLateCrewGetsAnAdvisoryReserveCrewProposal() {
        FlightInstance ai302 = fx.flight("AI302", "BLR", "HYD", "06:00", "07:20", "VT-CCC");
        fx.crew(fx.f("AI101"), ai302, 40);
        List<ProposalDraft> blr = generate(DisruptionType.AIRCRAFT_FAULT, 120, "BLR", 1);
        ProposalDraft crew = blr.stream().filter(d -> d.actionType() == ProposalActionType.CREW_REALLOCATION)
                .findFirst().orElseThrow();
        assertFalse(crew.executable());
        assertEquals("Arrange a reserve crew for AI302", crew.title());
        assertEquals("CREW_RESERVE", crew.plannedChanges().get("kind"));
    }

    @Test
    void anAirportThatOnlyReceivesALateArrivalGetsAnArrivalPlan() {
        // DEL's own departure AI103 already has a decision: only AI102's late arrival is left.
        List<ProposalDraft> del = generate(DisruptionType.AIRCRAFT_FAULT, 120, "DEL", 2,
                DecisionEffects.none(), List.of(), Set.of(fx.id("AI103")), Set.of());
        assertEquals(List.of(ProposalActionType.ARRIVAL_REPLAN), types(del));
        assertTrue(del.get(0).title().startsWith("Plan for AI102 arriving"));
        assertFalse(del.get(0).executable());
    }

    @Test
    void upstreamDecisionsChangeWhatIsProposedDownstream() {
        ResolutionProposal swap = ResolutionProposal.builder().id(7L).airportCode("BOM").hop(0)
                .actionType(ProposalActionType.AIRCRAFT_SWAP).title("Swap VT-AAA on AI101 with VT-XXX from AI201")
                .status(ProposalStatus.ACCEPTED).decidedBy("bom.ops").decidedAt(Instant.parse("2026-11-12T02:05:00Z"))
                .plannedChanges(new java.util.LinkedHashMap<>(Map.of("kind", "AIRCRAFT_SWAP",
                        "flight_id", fx.id("AI101").toString(), "swap_flight_id", fx.id("AI201").toString(),
                        "flight_delay_after", 0, "swap_flight_delay_after", 0)))
                .build();
        UpstreamDecision upstream = new UpstreamDecision(7L, "BOM", 0, ProposalActionType.AIRCRAFT_SWAP, swap.getTitle(),
                "ACCEPTED", "bom.ops", swap.getDecidedAt());
        List<ProposalDraft> blr = generate(DisruptionType.AIRCRAFT_FAULT, 120, "BLR", 1,
                DecisionEffects.from(List.of(swap)), List.of(upstream), Set.of(), Set.of());
        assertTrue(blr.isEmpty(), "AI101 now leaves on time: nothing to do at BLR");

        ResolutionProposal retime = ResolutionProposal.builder().id(8L).airportCode("BOM").hop(0)
                .actionType(ProposalActionType.DELAY_ADJUSTMENT).title("Re-time AI101 (+60)")
                .status(ProposalStatus.ACCEPTED).decidedAt(Instant.parse("2026-11-12T02:05:00Z"))
                .plannedChanges(new java.util.LinkedHashMap<>(Map.of("kind", "DELAY", "flights",
                        List.of(Map.of("flight_id", fx.id("AI101").toString(), "delay_minutes", 60)))))
                .build();
        UpstreamDecision upstreamRetime = new UpstreamDecision(8L, "BOM", 0, ProposalActionType.DELAY_ADJUSTMENT,
                retime.getTitle(), "ACCEPTED", "bom.ops", retime.getDecidedAt());
        List<ProposalDraft> after = generate(DisruptionType.AIRCRAFT_FAULT, 120, "BLR", 1,
                DecisionEffects.from(List.of(retime)), List.of(upstreamRetime), Set.of(), Set.of());
        assertEquals("Re-time AI102 to 11:50 (+50 min)", after.get(0).title());
        assertTrue(after.get(0).reason().contains("Takes into account 1 upstream decision(s)"));
    }

    @Test
    void rejectedActionsAndDecidedFlightsAreNotProposedAgain() {
        List<ProposalDraft> all = generate(DisruptionType.AIRCRAFT_FAULT, 120, "BOM", 0);
        String retimeKey = all.get(0).actionKey();
        List<ProposalDraft> withoutRejected = generate(DisruptionType.AIRCRAFT_FAULT, 120, "BOM", 0,
                DecisionEffects.none(), List.of(), Set.of(), Set.of(retimeKey));
        assertEquals(List.of(ProposalActionType.AIRCRAFT_SWAP), types(withoutRejected));
        assertTrue(generate(DisruptionType.AIRCRAFT_FAULT, 120, "BOM", 0, DecisionEffects.none(), List.of(),
                Set.of(fx.id("AI101")), Set.of()).isEmpty());
    }

    @Test
    void everyProposalCarriesTheRequiredFields() {
        for (String airport : List.of("BOM", "BLR", "DEL")) {
            for (ProposalDraft draft : generate(DisruptionType.AIRCRAFT_FAULT, 120, airport,
                    airport.equals("BOM") ? 0 : airport.equals("BLR") ? 1 : 2)) {
                assertNotNull(draft.actionKey());
                assertFalse(draft.title().isBlank());
                assertFalse(draft.reason().isBlank());
                assertFalse(draft.affectedFlightIds().isEmpty());
                assertFalse(draft.expectedImpact().isEmpty());
                assertFalse(draft.tradeOffs().isEmpty());
                assertFalse(draft.constraints().isEmpty());
                assertNotNull(draft.plannedChanges().get("kind"));
                assertEquals(draft.actionType().executable(), draft.executable());
            }
        }
    }

    @Test
    void nothingIsProposedForAnAirportWithoutDelay() {
        assertTrue(generate(DisruptionType.AIRCRAFT_FAULT, 120, "HYD", 2).isEmpty());
        // 5 min: absorbed by the 10 min rotation slack and the 5 min connection slack.
        assertTrue(generate(DisruptionType.AIRCRAFT_FAULT, 5, "BLR", 1).isEmpty());
    }
}
