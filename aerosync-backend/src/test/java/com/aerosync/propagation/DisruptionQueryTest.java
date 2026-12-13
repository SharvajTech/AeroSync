package com.aerosync.propagation;

import com.aerosync.dto.propagation.DecisionDto;
import com.aerosync.dto.propagation.DisruptionSummaryDto;
import com.aerosync.dto.propagation.InvolvedAirportDto;
import com.aerosync.dto.propagation.PageDto;
import com.aerosync.dto.propagation.PropagatedFlightDto;
import com.aerosync.dto.propagation.PropagationTreeDto;
import com.aerosync.dto.propagation.ProposalDto;
import com.aerosync.events.EventTypes;
import com.aerosync.events.OperationalEventDto;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.ResourceNotFoundException;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.DisruptionWorkflowService.ReportCommand;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.aerosync.propagation.NetworkFixture.BLR_OPS;
import static com.aerosync.propagation.NetworkFixture.BOM_OPS;
import static com.aerosync.propagation.NetworkFixture.BOM_VIEWER;
import static com.aerosync.propagation.NetworkFixture.CCU_OPS;
import static com.aerosync.propagation.NetworkFixture.DEL_OPS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What each operator may see of a shared disruption (authorization on the read side, D). */
class DisruptionQueryTest {

    private final NetworkFixture fx = new NetworkFixture().withDefaultNetwork();
    private final long id = fx.workflow.report(new ReportCommand(fx.id("AI101"), DisruptionType.AIRCRAFT_FAULT, 120,
            null, null, "query-test"), BOM_OPS).disruption().getId();

    private DisruptionSummaryDto summaryFor(AuthenticatedUser user) {
        List<DisruptionSummaryDto> list = fx.queries.summaries(user, user.scope());
        assertEquals(1, list.size());
        return list.get(0);
    }

    private Set<String> proposalAirports(AuthenticatedUser user) {
        return fx.queries.proposals(id, user, null).stream().map(ProposalDto::airport).collect(Collectors.toSet());
    }

    private void accept(String airport, ProposalActionType type, AuthenticatedUser user) {
        ResolutionProposal p = fx.proposals(id, airport, ProposalStatus.PENDING).stream()
                .filter(x -> x.getActionType() == type).findFirst().orElseThrow();
        fx.decisions.accept(p.getId(), p.getVersion(), null, user);
    }

    @Test
    void everyInvolvedAirportSeesTheSharedDisruptionWithItsHop() {
        DisruptionSummaryDto bom = summaryFor(BOM_OPS);
        assertEquals("NETWORK", bom.workflow());
        assertEquals(0, bom.myHop());
        assertEquals(2, bom.pendingForMe());

        DisruptionSummaryDto blr = summaryFor(BLR_OPS);
        assertEquals(1, blr.myHop());
        assertEquals(2, blr.pendingForMe());
        assertEquals("AI101", blr.flightNumber());
        assertEquals("BOM", blr.originAirport());

        DisruptionSummaryDto del = summaryFor(DEL_OPS);
        assertEquals(2, del.myHop());
        assertEquals(1, del.pendingForMe());
        assertEquals(List.of("BOM", "BLR", "DEL", "HYD"), del.airports().stream().map(InvolvedAirportDto::airport).toList());
    }

    @Test
    void anUnrelatedAirportSeesNothing() {
        assertTrue(fx.queries.summaries(CCU_OPS, CCU_OPS.scope()).isEmpty());
        assertThrows(ResourceNotFoundException.class, () -> fx.queries.detail(id, CCU_OPS));
        assertThrows(ResourceNotFoundException.class, () -> fx.queries.propagation(id, CCU_OPS));
        assertThrows(ResourceNotFoundException.class, () -> fx.queries.proposals(id, CCU_OPS, null));
        assertThrows(ResourceNotFoundException.class, () -> fx.queries.history(id, CCU_OPS, 0, 25));
        assertThrows(ResourceNotFoundException.class, () -> fx.queries.activity(CCU_OPS, CCU_OPS.scope(), id, 0, 25));
        assertTrue(fx.queries.activity(CCU_OPS, CCU_OPS.scope(), null, 0, 25).items().isEmpty());
    }

    @Test
    void pendingProposalsAreVisibleOnlyAtTheirOwnAirport() {
        assertEquals(Set.of("BOM"), proposalAirports(BOM_OPS));
        assertEquals(Set.of("BLR"), proposalAirports(BLR_OPS));
        assertEquals(Set.of("DEL"), proposalAirports(DEL_OPS));
        assertTrue(proposalAirports(NetworkFixture.controller("hyd.ops", "HYD")).isEmpty());
        // Counts of other airports' pending proposals are not revealed either.
        InvolvedAirportDto bomSeenByBlr = summaryFor(BLR_OPS).airports().stream()
                .filter(a -> a.airport().equals("BOM")).findFirst().orElseThrow();
        assertEquals(0, bomSeenByBlr.pending());
        assertFalse(bomSeenByBlr.mine());
        assertNull(bomSeenByBlr.proposalNote());
    }

    @Test
    void upstreamDecisionsAreVisibleDownstreamButNotTheOtherWayRound() {
        accept("BOM", ProposalActionType.DELAY_ADJUSTMENT, BOM_OPS);
        accept("BLR", ProposalActionType.DELAY_ADJUSTMENT, BLR_OPS);

        // BLR sees BOM's decision; DEL sees BOM's and BLR's.
        assertEquals(Set.of("BOM", "BLR"), proposalAirports(BLR_OPS));
        assertEquals(Set.of("BOM", "BLR", "DEL"), proposalAirports(DEL_OPS));
        List<ProposalDto> seenByDel = fx.queries.proposals(id, DEL_OPS, null);
        assertTrue(seenByDel.stream().filter(p -> !p.airport().equals("DEL"))
                .allMatch(p -> p.status().equals("ACCEPTED") || p.status().equals("SUPERSEDED")
                        || p.status().equals("REJECTED") || p.status().equals("EXECUTED")));
        assertTrue(seenByDel.stream().filter(p -> !p.airport().equals("DEL")).noneMatch(ProposalDto::canDecide));
        // BOM does not see BLR's proposals or decisions without access to BLR.
        assertEquals(Set.of("BOM"), proposalAirports(BOM_OPS));

        List<DecisionDto> delHistory = fx.queries.history(id, DEL_OPS, 0, 25).items();
        assertEquals(Set.of("BOM", "BLR"), delHistory.stream().map(DecisionDto::airport).collect(Collectors.toSet()));
        List<DecisionDto> bomHistory = fx.queries.history(id, BOM_OPS, 0, 25).items();
        assertEquals(Set.of("BOM"), bomHistory.stream().map(DecisionDto::airport).collect(Collectors.toSet()));
    }

    @Test
    void onlyControllersOfTheAirportMayDecide() {
        assertTrue(fx.queries.proposals(id, BOM_OPS, null).stream().allMatch(ProposalDto::canDecide));
        assertTrue(fx.queries.proposals(id, BOM_VIEWER, null).stream().noneMatch(ProposalDto::canDecide));
        assertEquals(0, summaryFor(BOM_VIEWER).pendingForMe());
    }

    @Test
    void thePropagationTreeShowsHopsEdgesAndVisibleDecisions() {
        accept("BOM", ProposalActionType.AIRCRAFT_SWAP, BOM_OPS);
        PropagationTreeDto tree = fx.queries.propagation(id, DEL_OPS);
        assertEquals(2, tree.maxDepth());
        assertEquals(fx.id("AI101"), tree.rootFlightId());
        assertEquals(List.of(0, 1, 1, 2), tree.flights().stream().map(PropagatedFlightDto::hop).toList());
        assertEquals(3, tree.edges().size(), "AI101->AI102, AI102->AI103, AI101->AI301");
        PropagatedFlightDto ai101 = tree.flights().get(0);
        assertEquals(1, ai101.decisions().size(), "DEL sees BOM's accepted swap on AI101");
        assertEquals("ACCEPTED", ai101.decisions().get(0).status());
        assertEquals("BOM", ai101.decisions().get(0).airport());
        assertEquals(0, tree.flights().get(1).expectedDelayMinutes(), "after the swap");
        assertEquals("COMPLETE", tree.propagationStatus());
    }

    @Test
    void activityIsFilteredAndPaged() {
        PageDto<OperationalEventDto> blr = fx.queries.activity(BLR_OPS, BLR_OPS.scope(), null, 0, 2);
        assertEquals(2, blr.items().size());
        assertTrue(blr.total() >= 2);
        PageDto<OperationalEventDto> all = fx.queries.activity(BLR_OPS, BLR_OPS.scope(), null, 0, 100);
        assertTrue(all.items().stream().noneMatch(e -> e.type().equals(EventTypes.DISRUPTION_CREATED)),
                "BOM-only events are not shown at BLR");
        assertTrue(all.items().stream().noneMatch(e -> e.type().equals(EventTypes.PROPOSALS_GENERATED)
                && !"BLR".equals(e.airport())));
        List<Long> ids = all.items().stream().map(OperationalEventDto::id).toList();
        assertEquals(ids.stream().sorted(java.util.Comparator.reverseOrder()).toList(), ids, "newest first");
        assertThrows(InvalidRequestParameterException.class,
                () -> fx.queries.activity(BLR_OPS, BLR_OPS.scope(), null, 0, 101));
        assertThrows(InvalidRequestParameterException.class,
                () -> fx.queries.activity(BLR_OPS, BLR_OPS.scope(), null, -1, 10));
    }

    @Test
    void theExistingDisruptionListAlsoShowsPropagatedDisruptions() {
        assertEquals(1, fx.disruptionService.getDisruptions(AirportScope.of("DEL")).size());
        assertEquals(1, fx.disruptionService.getDisruptions(AirportScope.of("HYD")).size());
        assertTrue(fx.disruptionService.getDisruptions(AirportScope.of("CCU")).isEmpty());
        assertTrue(fx.disruptionService.getDisruptions(AirportScope.of("MAA")).isEmpty(), "hop 3 is not reached");
    }
}
