package com.aerosync.propagation;

import com.aerosync.model.DependencyType;
import com.aerosync.model.DisruptionAirport.Involvement;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.FlightInstanceStatus;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.PropagationPlanner.AirportImpact;
import com.aerosync.propagation.PropagationPlanner.Plan;
import com.aerosync.propagation.PropagationPlanner.PlannedFlight;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Two-hop propagation over the recorded connected-flight graph (pure planning, no database). */
class PropagationPlannerTest {

    private final NetworkFixture fx = new NetworkFixture().withDefaultNetwork();

    private Plan plan(String flight, int delay) {
        return plan(flight, delay, fx.settings, DecisionEffects.none());
    }

    private Plan plan(String flight, int delay, PropagationSettings settings, DecisionEffects effects) {
        return PropagationPlanner.plan(fx.snapshot(flight), delay, settings, effects, fx.network);
    }

    private PlannedFlight flight(Plan plan, String number) {
        return plan.flight(fx.id(number)).orElseThrow(() -> new AssertionError(number + " not reached"));
    }

    @Test
    void bomDisruptionReachesBlrAtHopOneAndDelAtHopTwoAndStops() {
        Plan plan = plan("AI101", 120);

        assertEquals(0, flight(plan, "AI101").hop());
        assertEquals(1, flight(plan, "AI102").hop());
        assertEquals(2, flight(plan, "AI103").hop());
        // AI104 (HYD-MAA) is the third rotation hop: never propagated.
        assertTrue(plan.flight(fx.id("AI104")).isEmpty());
        assertTrue(plan.depthLimitReached());
        assertTrue(plan.notes().stream().anyMatch(n -> n.contains("beyond the maximum depth of 2")));

        assertEquals(Map.of("BOM", 0, "BLR", 1, "DEL", 2, "HYD", 2),
                Map.of("BOM", hop(plan, "BOM"), "BLR", hop(plan, "BLR"), "DEL", hop(plan, "DEL"), "HYD", hop(plan, "HYD")));
        assertTrue(plan.airport("MAA").isEmpty(), "no third-hop airport");
        assertEquals(Involvement.ORIGIN, plan.airport("BOM").orElseThrow().involvement());
        assertEquals(Involvement.DEPARTURES_AND_ARRIVALS, plan.airport("BLR").orElseThrow().involvement());
        assertEquals(Involvement.DEPARTURES_AND_ARRIVALS, plan.airport("DEL").orElseThrow().involvement());
        // HYD only receives the hop-1 connection AI301; AI103 (hop 2) arrives there at hop 3, which is out.
        AirportImpact hyd = plan.airport("HYD").orElseThrow();
        assertEquals(Involvement.ARRIVALS, hyd.involvement());
        assertEquals(List.of(fx.id("AI301")), hyd.arrivingFlightIds());
    }

    @Test
    void recordsTheParentDependencyAndTheFullPath() {
        Plan plan = plan("AI101", 120);
        PlannedFlight ai103 = flight(plan, "AI103");
        assertEquals(fx.id("AI102"), ai103.parentFlightId());
        assertEquals(DependencyType.AIRCRAFT_ROTATION, ai103.via().type());
        assertEquals(List.of(fx.id("AI101"), fx.id("AI102"), fx.id("AI103")), ai103.path());
        assertNull(flight(plan, "AI101").parentFlightId());
        assertEquals(List.of(fx.id("AI101")), flight(plan, "AI101").path());
    }

    @Test
    void expectedDelaysSubtractTheSlackOfEachConnection() {
        Plan plan = plan("AI101", 120);
        assertEquals(120, flight(plan, "AI101").expectedDelayMinutes());
        // 45 min ground time - 35 min minimum turnaround = 10 min slack per rotation.
        assertEquals(10, flight(plan, "AI102").slackMinutes());
        assertEquals(110, flight(plan, "AI102").expectedDelayMinutes());
        assertEquals(100, flight(plan, "AI103").expectedDelayMinutes());
        assertEquals(DependencyType.AIRCRAFT_ROTATION, flight(plan, "AI102").delayCause());
    }

    @Test
    void aDelaySmallerThanTheSlackIsAbsorbed() {
        Plan plan = plan("AI101", 8);
        assertEquals(0, flight(plan, "AI102").expectedDelayMinutes());
        assertTrue(flight(plan, "AI102").note().startsWith("Absorbed by 10 min of slack"));
        assertEquals(0, flight(plan, "AI103").expectedDelayMinutes());
    }

    @Test
    void aPassengerConnectionIsARiskNotADelay() {
        Plan plan = plan("AI101", 120);
        PlannedFlight ai301 = flight(plan, "AI301");
        assertEquals(1, ai301.hop());
        assertEquals(0, ai301.expectedDelayMinutes(), "the connecting flight does not wait by itself");
        assertEquals(DependencyType.PASSENGER_CONNECTION, ai301.delayCause());
        assertEquals(1, plan.connectionRisks().size());
        PropagationPlanner.ConnectionRisk risk = plan.connectionRisks().get(0);
        // Gap 35 min, MCT 30 -> 5 min slack; 120 min late -> 115 min short.
        assertEquals(115, risk.shortfallMinutes());
        assertEquals(42, risk.passengers());
        assertTrue(ai301.note().contains("short by 115 min (42 passengers)"));
    }

    @Test
    void aCancelledConnectedFlightCarriesNoDelayOnwards() {
        FlightInstance ai102 = fx.f("AI102");
        ai102.setStatus(FlightInstanceStatus.CANCELLED);
        Plan plan = plan("AI101", 120);
        assertEquals(0, flight(plan, "AI102").expectedDelayMinutes());
        assertEquals("Cancelled: carries no delay onwards", flight(plan, "AI102").note());
        assertEquals(0, flight(plan, "AI103").expectedDelayMinutes());
    }

    @Test
    void anAlreadyDepartedFlightIsNotAffected() {
        fx.f("AI102").setStatus(FlightInstanceStatus.DEPARTED);
        Plan plan = plan("AI101", 120);
        assertEquals(0, flight(plan, "AI102").expectedDelayMinutes());
        assertEquals("Already departed on time: not affected", flight(plan, "AI102").note());
        assertEquals(0, flight(plan, "AI103").expectedDelayMinutes());
    }

    @Test
    void aFlightThatDepartedLateStillPassesItsRecordedDelayOn() {
        // The upstream disruption can no longer move AI102, but its real 30 min delay still reaches AI103.
        fx.f("AI102").setStatus(FlightInstanceStatus.DEPARTED);
        fx.f("AI102").setDelayMinutes(30);
        Plan plan = plan("AI101", 120);
        assertEquals(30, flight(plan, "AI102").expectedDelayMinutes());
        assertTrue(flight(plan, "AI102").note().startsWith("Already departed: its recorded delay of 30 min"));
        assertEquals(20, flight(plan, "AI103").expectedDelayMinutes(), "30 - 10 min of slack");
    }

    @Test
    void aDivertedFlightCarriesNoDelayOnwards() {
        fx.f("AI102").setStatus(FlightInstanceStatus.DIVERTED);
        Plan plan = plan("AI101", 120);
        assertEquals(0, flight(plan, "AI102").expectedDelayMinutes());
        assertEquals("Diverted: carries no delay onwards", flight(plan, "AI102").note());
        assertEquals(0, flight(plan, "AI103").expectedDelayMinutes());
    }

    @Test
    void anAlreadyDelayedFlightKeepsTheLargerDelay() {
        fx.f("AI102").setDelayMinutes(150);
        Plan plan = plan("AI101", 120);
        assertEquals(150, flight(plan, "AI102").expectedDelayMinutes());
        assertTrue(flight(plan, "AI102").note().contains("larger than the induced 110 min"));
        // The larger recorded delay is what travels on: 150 - 10 min of slack.
        assertEquals(140, flight(plan, "AI103").expectedDelayMinutes());
    }

    @Test
    void withoutARecordedRelationshipNothingIsInvented() {
        // AI201 BOM-CCU has no dependencies at all.
        Plan plan = plan("AI201", 90);
        assertEquals(1, plan.flights().size());
        assertFalse(plan.depthLimitReached());
        // Only the arrival airport is informed (hop 1); nothing further.
        assertEquals(List.of("BOM", "CCU"), plan.airports().stream().map(AirportImpact::airportCode).toList());
        assertEquals(Involvement.ARRIVALS, plan.airport("CCU").orElseThrow().involvement());
    }

    @Test
    void sharingAnAirportIsNotAConnection() {
        // AI201 also departs BOM after AI101, but no dependency links them.
        assertTrue(plan("AI101", 120).flight(fx.id("AI201")).isEmpty());
    }

    @Test
    void onlyDownstreamFlightsArePropagatedNotTheOnesTheFlightDependsOn() {
        Plan plan = plan("AI102", 60);
        assertTrue(plan.flight(fx.id("AI101")).isEmpty(), "AI101 feeds AI102; it is not affected by it");
        assertEquals(1, flight(plan, "AI103").hop());
        assertEquals(2, flight(plan, "AI104").hop());
    }

    @Test
    void aCycleInTheGraphDoesNotLoop() {
        fx.rotation(fx.f("AI103"), fx.f("AI101"), 35);
        Plan plan = plan("AI101", 120, fx.settings.withMaxDepth(4), DecisionEffects.none());
        assertEquals(1, plan.flights().stream().filter(f -> f.flightId().equals(fx.id("AI101"))).count());
        assertEquals(120, flight(plan, "AI101").expectedDelayMinutes(), "the disrupted flight's delay is given");
        assertTrue(plan.notes().stream().anyMatch(n -> n.contains("back into the disrupted flight")));
    }

    @Test
    void aLoopAmongDownstreamFlightsIsBrokenAndReported() {
        // Bad data: AI103 "feeds" AI102, which feeds AI103.
        fx.rotation(fx.f("AI103"), fx.f("AI102"), 35);
        Plan plan = plan("AI101", 120, fx.settings.withMaxDepth(4), DecisionEffects.none());
        assertEquals(110, flight(plan, "AI102").expectedDelayMinutes());
        assertEquals(100, flight(plan, "AI103").expectedDelayMinutes());
        assertEquals(75, flight(plan, "AI104").expectedDelayMinutes(), "11:00 -> 12:00 = 60 - 35 = 25 min slack");
        assertTrue(plan.notes().stream().anyMatch(n -> n.contains("closing a loop were ignored")));
    }

    // ── Strongest valid constraint ──────────────────────────────────────────

    @Test
    void aFlightWithSeveralIncomingDependenciesTakesTheStrongestNotTheFirstVisited() {
        // AI501 is reached first (hop 1) through a weak operational constraint from AI101, but its crew
        // comes from AI102 (hop 1), which is 110 min late: the crew is the binding constraint.
        FlightInstance ai501 = fx.flight("AI501", "DEL", "MAA", "09:00", "11:00", "VT-XXX");
        fx.constraint(fx.f("AI101"), ai501, 0.2);
        fx.crew(fx.f("AI102"), ai501, 40);
        Plan plan = plan("AI101", 120);
        PlannedFlight result = flight(plan, "AI501");
        assertEquals(1, result.hop(), "the hop is the shortest dependency distance");
        // Crew: 08:15 -> 09:00 = 45 min - 40 min = 5 min slack; 110 - 5 = 105.
        assertEquals(105, result.expectedDelayMinutes());
        assertEquals(DependencyType.CREW_ROTATION, result.delayCause());
        assertEquals(fx.id("AI102"), result.parentFlightId());
        assertEquals(List.of(fx.id("AI101"), fx.id("AI102"), fx.id("AI501")), result.path());
        assertEquals(5, result.slackMinutes());
    }

    @Test
    void theStrongestConstraintIsTheSameWhicheverOrderTheDependenciesWereRecordedIn() {
        for (boolean crewFirst : List.of(true, false)) {
            NetworkFixture net = new NetworkFixture().withDefaultNetwork();
            FlightInstance ai501 = net.flight("AI501", "DEL", "MAA", "09:00", "11:00", "VT-XXX");
            if (crewFirst) {
                net.crew(net.f("AI102"), ai501, 40);
                net.constraint(net.f("AI101"), ai501, 0.2);
            } else {
                net.constraint(net.f("AI101"), ai501, 0.2);
                net.crew(net.f("AI102"), ai501, 40);
            }
            Plan plan = PropagationPlanner.plan(net.snapshot("AI101"), 120, net.settings, DecisionEffects.none(),
                    net.network);
            assertEquals(105, plan.flight(ai501.getFlightId()).orElseThrow().expectedDelayMinutes());
        }
    }

    @Test
    void aDependencyBetweenTwoFlightsAtTheMaximumDepthIsStillEvaluated() {
        // AI101 -crew-> AI301 (hop 1) -rotation-> AI303 (hop 2) -crew-> AI103 (hop 2 through AI102).
        fx.crew(fx.f("AI101"), fx.f("AI301"), 30);                  // 35 - 30 = 5 slack: AI301 115
        FlightInstance ai303 = fx.flight("AI303", "HYD", "DEL", "07:20", "08:40", "VT-CCC");
        fx.rotation(fx.f("AI301"), ai303, 35);                       // 40 - 35 = 5 slack: AI303 110
        fx.crew(ai303, fx.f("AI103"), 20);                           // 20 - 20 = 0 slack: AI103 110
        Plan plan = plan("AI101", 120);
        assertEquals(2, flight(plan, "AI303").hop());
        PlannedFlight ai103 = flight(plan, "AI103");
        assertEquals(2, ai103.hop());
        assertEquals(110, ai103.expectedDelayMinutes(), "the crew from AI303 binds, not the aircraft (100)");
        assertEquals(fx.id("AI303"), ai103.parentFlightId());
        assertTrue(plan.edges().stream().anyMatch(e -> e.sourceFlightId().equals(ai303.getFlightId())
                && e.targetFlightId().equals(fx.id("AI103"))), "the edge is part of the plan");
    }

    @Test
    void onATieTheTighterSlackIsTheReportedConstraint() {
        FlightInstance ai302 = fx.flight("AI302", "BLR", "HYD", "06:00", "07:20", "VT-CCC");
        // Gap 75 min. Crew minimum 55: slack 20 -> 100. Operational minimum 75: slack 0 -> 120 x 0.8333 = 100.
        fx.crew(fx.f("AI101"), ai302, 55);
        fx.dependency(fx.f("AI101"), ai302, DependencyType.OPERATIONAL_CONSTRAINT, 0.8333, 75, Map.of());
        PlannedFlight result = flight(plan("AI101", 120), "AI302");
        assertEquals(100, result.expectedDelayMinutes());
        assertEquals(0, result.slackMinutes());
        assertEquals(DependencyType.OPERATIONAL_CONSTRAINT, result.delayCause());
    }

    // ── Per dependency type ─────────────────────────────────────────────────

    @Test
    void aPassengerConnectionNeverPassesTheAircraftDelayOn() {
        // AI301 only has connecting passengers from AI101; its own aircraft continues to AI303.
        FlightInstance ai303 = fx.flight("AI303", "HYD", "DEL", "07:20", "08:40", "VT-CCC");
        fx.rotation(fx.f("AI301"), ai303, 35);
        Plan plan = plan("AI101", 300);
        assertEquals(0, flight(plan, "AI301").expectedDelayMinutes());
        assertEquals(0, flight(plan, "AI303").expectedDelayMinutes());
        assertEquals(1, plan.connectionRisks().size(), "only the passengers are at risk");
        assertEquals(fx.id("AI301"), plan.connectionRisks().get(0).connectingFlightId());
    }

    @Test
    void aConnectionWithEnoughSlackIsNotAtRisk() {
        // Gap 35 min, MCT 30: a 5 min delay is absorbed.
        Plan plan = plan("AI101", 5);
        assertTrue(plan.connectionRisks().isEmpty());
        assertEquals(DependencyType.PASSENGER_CONNECTION, flight(plan, "AI301").delayCause());
    }

    @Test
    void aReserveCrewRemovesOnlyTheCrewConstraint() {
        // AI102 waits for its aircraft (slack 10) and its crew (minimum 45, slack 0).
        fx.crew(fx.f("AI101"), fx.f("AI102"), 45);
        Plan before = plan("AI101", 120);
        assertEquals(120, flight(before, "AI102").expectedDelayMinutes());
        assertEquals(DependencyType.CREW_ROTATION, flight(before, "AI102").delayCause());
        assertEquals(110, flight(before, "AI103").expectedDelayMinutes());

        ResolutionProposal reserve = inEffect(ProposalActionType.CREW_REALLOCATION,
                Map.of("kind", "CREW_RESERVE", "flight_id", fx.id("AI102").toString()));
        Plan after = plan("AI101", 120, fx.settings, DecisionEffects.from(List.of(reserve)));
        PlannedFlight ai102 = flight(after, "AI102");
        assertEquals(110, ai102.expectedDelayMinutes(), "the aircraft still arrives late");
        assertEquals(DependencyType.AIRCRAFT_ROTATION, ai102.delayCause());
        assertTrue(ai102.note().contains("Reserve crew arranged"));
        assertEquals(100, flight(after, "AI103").expectedDelayMinutes(), "less delay travels on");
    }

    @Test
    void theDependencysOwnMinimumConnectionIsUsedBeforeTheDefault() {
        FlightInstance ai302 = fx.flight("AI302", "BLR", "HYD", "06:00", "07:20", "VT-CCC");
        fx.dependency(fx.f("AI101"), ai302, DependencyType.CREW_ROTATION, 0.9, null, Map.of());
        // Gap 75 min - default crew connection 40 = 35 slack.
        assertEquals(85, flight(plan("AI101", 120), "AI302").expectedDelayMinutes());

        NetworkFixture other = new NetworkFixture().withDefaultNetwork();
        FlightInstance g = other.flight("AI302", "BLR", "HYD", "06:00", "07:20", "VT-CCC");
        other.crew(other.f("AI101"), g, 60);
        // Gap 75 min - recorded 60 = 15 slack.
        assertEquals(105, PropagationPlanner.plan(other.snapshot("AI101"), 120, other.settings,
                DecisionEffects.none(), other.network).flight(g.getFlightId()).orElseThrow().expectedDelayMinutes());
    }

    @Test
    void anOperationalImpactWeightIsClampedToOne() {
        FlightInstance g = fx.flight("AI202", "BOM", "MAA", "03:30", "05:30", "VT-XXX");
        fx.constraint(fx.f("AI101"), g, 1.5);
        // (120 - 30) * min(1, 1.5): an impact weight never amplifies a delay.
        assertEquals(90, flight(plan("AI101", 120), "AI202").expectedDelayMinutes());
    }

    @Test
    void theImpactWeightDoesNotScaleAircraftRotations() {
        fx.dependencyRepository.findAll().stream()
                .filter(d -> d.getDependencyType() == DependencyType.AIRCRAFT_ROTATION)
                .forEach(d -> d.setImpactWeight(0.3));
        // Still 120 - 10: the aircraft cannot leave before it is there.
        assertEquals(110, flight(plan("AI101", 120), "AI102").expectedDelayMinutes());
    }

    // ── Graph limits and data gaps ──────────────────────────────────────────

    @Test
    void aFlightThatCannotBeLoadedStopsThePropagationThere() {
        UUID hidden = fx.id("AI102");
        NetworkData withGap = new NetworkData() {
            @Override
            public Map<UUID, NetworkFlight> flights(java.util.Collection<UUID> ids) {
                Map<UUID, NetworkFlight> all = new java.util.HashMap<>(fx.network.flights(ids));
                all.remove(hidden);
                return all;
            }

            @Override
            public List<com.aerosync.graph.DependencyRecord> outgoing(java.util.Collection<UUID> ids) {
                return fx.network.outgoing(ids);
            }
        };
        Plan plan = PropagationPlanner.plan(fx.snapshot("AI101"), 120, fx.settings, DecisionEffects.none(), withGap);
        assertTrue(plan.flight(hidden).isEmpty());
        assertTrue(plan.flight(fx.id("AI103")).isEmpty(), "only reachable through the missing flight");
        assertTrue(plan.flight(fx.id("AI301")).isPresent());
        assertTrue(plan.notes().stream().anyMatch(n -> n.contains("could not be loaded")));
        assertTrue(plan.edges().stream().noneMatch(e -> e.targetFlightId().equals(hidden)));
    }

    @Test
    void theFlightCapTruncatesThePlan() {
        PropagationSettings capped = new PropagationSettings(true, 2, java.time.Duration.ofHours(24), 1, 35, 40, 45,
                20, java.time.Duration.ofHours(6), java.time.ZoneId.of("UTC"));
        Plan plan = plan("AI101", 120, capped, DecisionEffects.none());
        assertTrue(plan.truncated());
        assertTrue(plan.flights().size() <= 2);
        assertTrue(plan.notes().stream().anyMatch(n -> n.startsWith("Stopped at 1 flights")));
    }

    // ── What-if simulation (used to judge aircraft swaps) ───────────────────

    @Test
    void aSimulationAppliesTheSameRulesAsAPlan() {
        PropagationPlanner.Simulation simulation = PropagationPlanner.simulate(Map.of(fx.id("AI101"), 120), 2,
                fx.settings, DecisionEffects.none(), fx.network, java.util.Set.of());
        assertEquals(120, simulation.delayOf(fx.id("AI101")));
        assertEquals(110, simulation.delayOf(fx.id("AI102")));
        assertEquals(100, simulation.delayOf(fx.id("AI103")));
        assertEquals(0, simulation.delayOf(fx.id("AI301")));
        assertEquals(330, simulation.totalDelayMinutes());
        assertEquals(3, simulation.delayedFlights());
        assertEquals(1, simulation.connectionRisks().size());
        assertTrue(simulation.depthLimitReached());
    }

    @Test
    void aSimulationCanIgnoreDependenciesAndStartFromSeveralFlights() {
        UUID rotation = fx.dependencyRepository.findAll().stream()
                .filter(d -> d.getSourceFlight().getFlightId().equals(fx.id("AI101"))
                        && d.getDependencyType() == DependencyType.AIRCRAFT_ROTATION)
                .findFirst().orElseThrow().getDependencyId();
        PropagationPlanner.Simulation simulation = PropagationPlanner.simulate(
                Map.of(fx.id("AI101"), 120, fx.id("AI201"), 15), 2, fx.settings, DecisionEffects.none(), fx.network,
                java.util.Set.of(rotation));
        assertEquals(0, simulation.delayOf(fx.id("AI102")), "the rotation is treated as removed");
        assertEquals(15, simulation.delayOf(fx.id("AI201")));
        assertEquals(135, simulation.totalDelayMinutes());
    }

    @Test
    void theMaximumDepthIsConfigurable() {
        Plan one = plan("AI101", 120, fx.settings.withMaxDepth(1), DecisionEffects.none());
        assertTrue(one.flight(fx.id("AI103")).isEmpty());
        assertTrue(one.airport("BLR").isPresent());
        assertTrue(one.airport("DEL").isEmpty(), "DEL would be hop 2");

        Plan three = plan("AI101", 120, fx.settings.withMaxDepth(3), DecisionEffects.none());
        assertEquals(3, flight(three, "AI104").hop());

        Plan zero = plan("AI101", 120, fx.settings.withMaxDepth(0), DecisionEffects.none());
        assertEquals(1, zero.flights().size());
        assertEquals(List.of("BOM"), zero.airports().stream().map(AirportImpact::airportCode).toList());
        assertTrue(zero.depthLimitReached());

        assertThrows(IllegalArgumentException.class, () -> fx.settings.withMaxDepth(5));
        assertThrows(IllegalArgumentException.class, () -> fx.settings.withMaxDepth(-1));
    }

    @Test
    void crewRotationsPropagateAndAnArrangedCrewStopsThem() {
        FlightInstance ai302 = fx.flight("AI302", "BLR", "HYD", "06:00", "07:20", "VT-CCC");
        fx.crew(fx.f("AI101"), ai302, 40);
        PlannedFlight crew = flight(plan("AI101", 120), "AI302");
        // Gap 75 min - 40 min crew connection = 35 min slack.
        assertEquals(85, crew.expectedDelayMinutes());
        assertEquals(DependencyType.CREW_ROTATION, crew.delayCause());

        ResolutionProposal arranged = inEffect(ProposalActionType.CREW_REALLOCATION,
                Map.of("kind", "CREW_RESERVE", "flight_id", ai302.getFlightId().toString()));
        PlannedFlight after = flight(plan("AI101", 120, fx.settings, DecisionEffects.from(List.of(arranged))), "AI302");
        assertEquals(0, after.expectedDelayMinutes());
        assertEquals("Reserve crew arranged by an accepted decision", after.note());
    }

    @Test
    void anOperationalConstraintIsWeighted() {
        FlightInstance g = fx.flight("AI202", "BOM", "MAA", "03:30", "05:30", "VT-XXX");
        fx.constraint(fx.f("AI101"), g, 0.5);
        // Same departure airport: gap between departures 30 min, no minimum: (120 - 30) * 0.5.
        assertEquals(45, flight(plan("AI101", 120), "AI202").expectedDelayMinutes());
    }

    @Test
    void acceptedDecisionsOverrideTheComputedDelays() {
        ResolutionProposal swap = inEffect(ProposalActionType.AIRCRAFT_SWAP, Map.of("kind", "AIRCRAFT_SWAP",
                "flight_id", fx.id("AI101").toString(), "swap_flight_id", fx.id("AI201").toString(),
                "flight_delay_after", 0, "swap_flight_delay_after", 0));
        Plan plan = plan("AI101", 120, fx.settings, DecisionEffects.from(List.of(swap)));
        assertEquals(0, flight(plan, "AI101").expectedDelayMinutes());
        assertTrue(flight(plan, "AI101").decided());
        assertEquals(0, flight(plan, "AI102").expectedDelayMinutes());
        assertEquals(0, flight(plan, "AI103").expectedDelayMinutes());
        assertTrue(plan.connectionRisks().isEmpty());
    }

    @Test
    void pendingOrRejectedProposalsChangeNothing() {
        ResolutionProposal pending = inEffect(ProposalActionType.DELAY_ADJUSTMENT, Map.of("kind", "DELAY",
                "flights", List.of(Map.of("flight_id", fx.id("AI101").toString(), "delay_minutes", 5))));
        pending.setStatus(ProposalStatus.PENDING);
        assertEquals(120, flight(plan("AI101", 120, fx.settings, DecisionEffects.from(List.of(pending))), "AI101")
                .expectedDelayMinutes());
        pending.setStatus(ProposalStatus.REJECTED);
        assertEquals(120, flight(plan("AI101", 120, fx.settings, DecisionEffects.from(List.of(pending))), "AI101")
                .expectedDelayMinutes());
    }

    @Test
    void aConnectionHandledByRebookingIsNoLongerARisk() {
        ResolutionProposal rebooked = inEffect(ProposalActionType.PASSENGER_REBOOKING, Map.of("kind", "REBOOKING",
                "inbound_flight_id", fx.id("AI101").toString(), "connecting_flight_id", fx.id("AI301").toString()));
        assertTrue(plan("AI101", 120, fx.settings, DecisionEffects.from(List.of(rebooked))).connectionRisks().isEmpty());
    }

    @Test
    void flightsBeyondTheHorizonAreNotReached() {
        FlightInstance late = fx.flight("AI999", "BLR", "DEL", "23:00", "23:59", "VT-CCC");
        late.getSchedule().setScheduledDeparture(Instant.parse("2026-11-14T05:00:00Z"));
        fx.rotation(fx.f("AI101"), late, 35);
        assertTrue(plan("AI101", 120).flight(late.getFlightId()).isEmpty());
    }

    private int hop(Plan plan, String airport) {
        return plan.airport(airport).orElseThrow(() -> new AssertionError(airport + " not involved")).hop();
    }

    private static ResolutionProposal inEffect(ProposalActionType type, Map<String, Object> changes) {
        return ResolutionProposal.builder().id(Math.abs(UUID.randomUUID().getMostSignificantBits() % 100000))
                .actionType(type).status(ProposalStatus.ACCEPTED).decidedAt(Instant.parse("2026-11-12T02:10:00Z"))
                .plannedChanges(new java.util.LinkedHashMap<>(changes)).build();
    }
}
