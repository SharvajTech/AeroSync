package com.aerosync.propagation;

import com.aerosync.events.EventTypes;
import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.ResourceNotFoundException;
import com.aerosync.exception.StateConflictException;
import com.aerosync.model.Disruption;
import com.aerosync.model.Disruption.DisruptionStatus;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.DisruptionAirport;
import com.aerosync.model.DisruptionAirport.ProposalGenerationStatus;
import com.aerosync.model.DisruptionPropagation;
import com.aerosync.model.FlightInstanceStatus;
import com.aerosync.model.OperationalEvent;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.DisruptionWorkflowService.ReportCommand;
import com.aerosync.propagation.DisruptionWorkflowService.ReportOutcome;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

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
 * Reporting, propagating and generating proposals for a shared disruption
 * (test areas A, E and the failure cases).
 */
class DisruptionWorkflowTest {

    private final NetworkFixture fx = new NetworkFixture().withDefaultNetwork();

    private ReportOutcome reportFault(String key) {
        return fx.workflow.report(new ReportCommand(fx.id("AI101"), DisruptionType.AIRCRAFT_FAULT, 120, null,
                null, key), BOM_OPS);
    }

    // ── A. Two-hop propagation ──────────────────────────────────────────────

    @Test
    void aBomDisruptionPropagatesToBlrAndDelAndNoFurther() {
        ReportOutcome outcome = reportFault("key-1");
        assertTrue(outcome.created());
        long id = outcome.disruption().getId();

        Disruption disruption = fx.disruption(id);
        assertEquals(Disruption.PropagationStatus.COMPLETE, disruption.getPropagationStatus());
        assertEquals(2, disruption.getPropagationMaxDepth());
        assertEquals("BOM", disruption.getOriginAirport());
        assertEquals("bom.ops", disruption.getReportedBy());
        assertEquals("MANUAL", disruption.getDetectionSource());
        assertEquals(fx.id("AI101"), disruption.getFlightInstanceId());

        List<DisruptionPropagation> records = fx.propagations(id);
        assertEquals(Map.of("AI101", 0, "AI102", 1, "AI301", 1, "AI103", 2),
                Map.of(records.get(0).getFlightNumber(), records.get(0).getHop(),
                        records.get(1).getFlightNumber(), records.get(1).getHop(),
                        records.get(2).getFlightNumber(), records.get(2).getHop(),
                        records.get(3).getFlightNumber(), records.get(3).getHop()));
        assertEquals(4, records.size(), "AI104 (third rotation hop) is not propagated");
        DisruptionPropagation ai103 = records.stream().filter(r -> r.getFlightNumber().equals("AI103")).findFirst()
                .orElseThrow();
        assertEquals("DEL", ai103.getAirportCode());
        assertEquals(fx.id("AI102"), ai103.getParentFlightId());
        assertEquals(List.of(fx.id("AI101").toString(), fx.id("AI102").toString(), fx.id("AI103").toString()),
                ai103.getPath());
        assertEquals(100, ai103.getExpectedDelayMinutes());

        assertEquals(Map.of("BOM", 0, "BLR", 1, "DEL", 2, "HYD", 2), NetworkFixture.hops(fx.airports(id)));
        assertTrue(disruption.getPropagationNote().contains("beyond the maximum depth of 2"));
    }

    @Test
    void eachAffectedAirportGetsItsOwnProposals() {
        long id = reportFault(null).disruption().getId();
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT, ProposalActionType.AIRCRAFT_SWAP),
                fx.proposals(id, "BOM").stream().map(ResolutionProposal::getActionType).toList());
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT, ProposalActionType.PASSENGER_REBOOKING),
                fx.proposals(id, "BLR").stream().map(ResolutionProposal::getActionType).toList());
        assertEquals(List.of(ProposalActionType.DELAY_ADJUSTMENT),
                fx.proposals(id, "DEL").stream().map(ResolutionProposal::getActionType).toList());
        assertTrue(fx.proposals(id, "HYD").isEmpty());
        for (ResolutionProposal p : fx.proposals(id, "BLR")) {
            assertEquals(ProposalStatus.PENDING, p.getStatus());
            assertEquals(1, p.getHop());
            assertEquals(1, p.getRevision());
            assertEquals(0L, p.getVersion());
            assertEquals(id, p.getDisruptionId());
            assertNotNull(p.getCreatedAt());
            assertTrue(p.getUpstreamDecisions().isEmpty());
        }
        Map<String, ProposalGenerationStatus> statuses = new java.util.HashMap<>();
        fx.airports(id).forEach(a -> statuses.put(a.getAirportCode(), a.getProposalStatus()));
        assertEquals(Map.of("BOM", ProposalGenerationStatus.GENERATED, "BLR", ProposalGenerationStatus.GENERATED,
                "DEL", ProposalGenerationStatus.GENERATED, "HYD", ProposalGenerationStatus.NONE_NEEDED), statuses);
        assertEquals(DisruptionStatus.PROPOSED, fx.disruption(id).getStatus());
        assertTrue(fx.proposals(id, "BOM").stream().noneMatch(p -> p.getStatus() != ProposalStatus.PENDING),
                "nothing is accepted or executed automatically");
        assertEquals(0, fx.f("AI101").getDelayMinutes().intValue(), "no flight record is changed by detection");
    }

    @Test
    void eventsGoOnlyToTheAirportsAllowedToSeeThem() {
        long id = reportFault(null).disruption().getId();
        OperationalEvent created = fx.events(EventTypes.DISRUPTION_CREATED).get(0);
        assertEquals(Set.of("BOM"), created.getAudience());
        OperationalEvent propagated = fx.events(EventTypes.DISRUPTION_PROPAGATED).get(0);
        assertEquals(Set.of("BOM", "BLR", "DEL", "HYD"), propagated.getAudience());
        for (OperationalEvent generated : fx.events(EventTypes.PROPOSALS_GENERATED)) {
            assertEquals(Set.of(generated.getAirportCode()), generated.getAudience(),
                    "an airport's pending proposals are announced to that airport only");
        }
        assertEquals(Set.of("BOM", "BLR", "DEL"), fx.events(EventTypes.PROPOSALS_GENERATED).stream()
                .map(OperationalEvent::getAirportCode).collect(java.util.stream.Collectors.toSet()));
        assertTrue(fx.events().stream().allMatch(e -> e.getDisruptionId() == id));
        assertTrue(fx.wakeups.get() > 0, "delivery is woken after commit");
    }

    // ── E. Idempotency ──────────────────────────────────────────────────────

    @Test
    void theSameReportTwiceCreatesOneDisruption() {
        long first = reportFault("dup-key").disruption().getId();
        int proposals = fx.proposalRows.rows().size();
        int records = fx.propagationRows.rows().size();
        int events = fx.events().size();

        ReportOutcome again = reportFault("dup-key");
        assertFalse(again.created());
        assertEquals(first, again.disruption().getId());
        assertEquals(1, fx.disruptions().size());
        assertEquals(proposals, fx.proposalRows.rows().size(), "no duplicate proposals");
        assertEquals(records, fx.propagationRows.rows().size(), "no duplicate propagation records");
        assertEquals(events, fx.events().size());
    }

    @Test
    void anOpenDisruptionOfTheSameFlightAndTypeIsReusedWithoutAKey() {
        long first = reportFault(null).disruption().getId();
        ReportOutcome again = reportFault(null);
        assertFalse(again.created());
        assertEquals(first, again.disruption().getId());
    }

    @Test
    void aKeyReusedForAnotherFlightIsRefused() {
        reportFault("shared");
        StateConflictException e = assertThrows(StateConflictException.class, () -> fx.workflow.report(
                new ReportCommand(fx.id("AI201"), DisruptionType.WEATHER_DELAY, 30, null, null, "shared"), BOM_OPS));
        assertEquals("idempotency_conflict", e.code());
    }

    @Test
    void concurrentReportsWithTheSameKeyCreateOneDisruption() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<ReportOutcome>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return reportFault("race-key");
            }));
        }
        start.countDown();
        Set<Long> ids = new java.util.HashSet<>();
        int created = 0;
        for (var future : futures) {
            ReportOutcome outcome = future.get(20, java.util.concurrent.TimeUnit.SECONDS);
            ids.add(outcome.disruption().getId());
            created += outcome.created() ? 1 : 0;
        }
        pool.shutdownNow();
        assertEquals(1, ids.size());
        assertEquals(1, created);
        assertEquals(1, fx.disruptions().size());
    }

    @Test
    void propagatingAndGeneratingAgainChangesNothing() {
        long id = reportFault(null).disruption().getId();
        int proposals = fx.proposalRows.rows().size();
        int records = fx.propagationRows.rows().size();
        int airports = fx.airportRows.rows().size();
        fx.workflow.propagateAndPropose(id);
        fx.workflow.refreshAirportIsolated(id, "BLR", "blr.ops");
        assertEquals(proposals, fx.proposalRows.rows().size());
        assertEquals(records, fx.propagationRows.rows().size());
        assertEquals(airports, fx.airportRows.rows().size());
    }

    // ── Validation and authorization of reporting ───────────────────────────

    @Test
    void onlyAControllerOfTheDepartureAirportMayReport() {
        assertThrows(AccessForbiddenException.class, () -> fx.workflow.report(new ReportCommand(fx.id("AI101"),
                DisruptionType.AIRCRAFT_FAULT, 60, null, null, null), BOM_VIEWER));
        assertThrows(AccessForbiddenException.class, () -> fx.workflow.report(new ReportCommand(fx.id("AI101"),
                DisruptionType.AIRCRAFT_FAULT, 60, null, null, null), BLR_OPS));
        assertThrows(ResourceNotFoundException.class, () -> fx.workflow.report(new ReportCommand(UUID.randomUUID(),
                DisruptionType.AIRCRAFT_FAULT, 60, null, null, null), BOM_OPS));
        assertTrue(fx.disruptions().isEmpty());
    }

    @Test
    void invalidReportsAreRejected() {
        assertThrows(InvalidRequestParameterException.class, () -> fx.workflow.report(new ReportCommand(fx.id("AI101"),
                DisruptionType.AIRCRAFT_FAULT, 2, null, null, null), BOM_OPS));
        assertThrows(InvalidRequestParameterException.class, () -> fx.workflow.report(new ReportCommand(fx.id("AI101"),
                DisruptionType.AIRCRAFT_FAULT, 2000, null, null, null), BOM_OPS));
        assertThrows(InvalidRequestParameterException.class, () -> fx.workflow.report(new ReportCommand(fx.id("AI101"),
                null, 60, null, null, null), BOM_OPS));
        fx.f("AI101").setStatus(FlightInstanceStatus.DEPARTED);
        StateConflictException e = assertThrows(StateConflictException.class, () -> reportFault(null));
        assertEquals("invalid_state", e.code());
    }

    // ── Failure handling ────────────────────────────────────────────────────

    @Test
    void aFailedProposalGenerationAtOneAirportDoesNotStopTheOthers() {
        fx.swapFinder = (flight, settings) -> {
            if (flight.origin().equals("BLR")) {
                throw new IllegalStateException("fleet data unavailable");
            }
            return new JpaSwapCandidateFinder(fx.flightRepository).find(flight, settings);
        };
        fx.wire();
        long id = reportFault(null).disruption().getId();

        DisruptionAirport blr = fx.airports(id).stream().filter(a -> a.getAirportCode().equals("BLR")).findFirst()
                .orElseThrow();
        assertEquals(ProposalGenerationStatus.FAILED, blr.getProposalStatus());
        assertTrue(blr.getProposalNote().contains("fleet data unavailable"));
        assertTrue(fx.proposals(id, "BLR").isEmpty());
        assertFalse(fx.proposals(id, "BOM").isEmpty(), "BOM still gets its proposals");
        assertFalse(fx.proposals(id, "DEL").isEmpty(), "DEL still gets its proposals");
        OperationalEvent failed = fx.events(EventTypes.PROPOSAL_GENERATION_FAILED).get(0);
        assertEquals(Set.of("BLR"), failed.getAudience());
        // BLR was still told about the disruption.
        assertTrue(fx.events(EventTypes.DISRUPTION_PROPAGATED).get(0).getAudience().contains("BLR"));
        assertEquals(DisruptionStatus.PROPOSED, fx.disruption(id).getStatus());
    }

    @Test
    void aFailedPropagationKeepsTheDisruption() {
        long id = reportFault(null).disruption().getId();
        fx.flights.removeIf(f -> f.getFlightId().equals(fx.id("AI101")));
        fx.workflow.afterDecision(id, 0);
        Disruption disruption = fx.disruption(id);
        assertEquals(Disruption.PropagationStatus.FAILED, disruption.getPropagationStatus());
        assertTrue(disruption.getPropagationNote().startsWith("Propagation failed"));
        assertEquals(1, fx.events(EventTypes.PROPAGATION_FAILED).size());
        assertFalse(fx.propagations(id).isEmpty(), "earlier records are kept");
    }

    @Test
    void resolvingClosesPendingProposalsButKeepsHistory() {
        long id = reportFault(null).disruption().getId();
        assertThrows(AccessForbiddenException.class, () -> fx.workflow.resolve(id, "done", BLR_OPS));
        fx.workflow.resolve(id, "Aircraft repaired", BOM_OPS);
        Disruption disruption = fx.disruption(id);
        assertEquals(DisruptionStatus.RESOLVED, disruption.getStatus());
        assertEquals("Aircraft repaired", disruption.getResolutionNote());
        assertTrue(fx.proposalRows.rows().stream().allMatch(p -> p.getStatus() == ProposalStatus.SUPERSEDED));
        assertEquals(5, fx.proposalRows.rows().size(), "nothing is deleted (2 BOM, 2 BLR, 1 DEL)");
        StateConflictException again = assertThrows(StateConflictException.class,
                () -> fx.workflow.resolve(id, "again", BOM_OPS));
        assertEquals("invalid_state", again.code());
    }

    @Test
    void anUnrelatedAirportCannotResolve() {
        long id = reportFault(null).disruption().getId();
        assertThrows(AccessForbiddenException.class, () -> fx.workflow.resolve(id, null, CCU_OPS));
        assertThrows(AccessForbiddenException.class, () -> fx.workflow.resolve(id, null, DEL_OPS));
    }

    @Test
    void theMonitorHandoffOpensRootCausesAndSkipsCoveredFlights() {
        PropagationMonitorHandoff handoff = new PropagationMonitorHandoff(fx.workflow, fx.propagationRepository);
        assertTrue(handoff.isRootRule("NETWORK_FLIGHT_DELAY"));
        assertTrue(handoff.isRootRule("AIRCRAFT_UNAVAILABLE"));
        assertFalse(handoff.isRootRule("TURNAROUND_CONFLICT"), "propagation computes the consequences itself");

        long id = reportFault(null).disruption().getId();
        assertEquals(Set.of(fx.id("AI102"), fx.id("AI103")),
                handoff.coveredFlights(List.of(fx.id("AI102"), fx.id("AI103"), fx.id("AI201"))));

        boolean created = handoff.open(new com.aerosync.monitoring.Detection("NETWORK_FLIGHT_DELAY|fi:" + fx.id("AI201"),
                "NETWORK_FLIGHT_DELAY", DisruptionType.FLIGHT_DELAY, "AI201", fx.id("AI201"), "BOM", "CCU",
                com.aerosync.model.DataOrigin.SYNTHETIC, Disruption.DisruptionSeverity.MEDIUM, 1.0, 40,
                "AI201 is 40 min late"));
        assertTrue(created);
        Disruption monitor = fx.disruptions().stream().filter(d -> !d.getId().equals(id)).findFirst().orElseThrow();
        assertEquals("MONITOR", monitor.getDetectionSource());
        assertEquals("NETWORK_FLIGHT_DELAY", monitor.getDetectionRule());
        assertEquals(Disruption.PropagationStatus.COMPLETE, monitor.getPropagationStatus());
        assertTrue(handoff.active());
    }

    @Test
    void switchingPropagationOffReturnsTheMonitorToItsOwnDisruptions() {
        fx.settings = new PropagationSettings(false, 2, java.time.Duration.ofHours(24), 200, 35, 40, 45, 20,
                java.time.Duration.ofHours(6), java.time.ZoneId.of("Asia/Kolkata"));
        fx.wire();
        assertFalse(new PropagationMonitorHandoff(fx.workflow, fx.propagationRepository).active());
    }
}
