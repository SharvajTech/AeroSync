package com.aerosync.propagation;

import com.aerosync.events.EventBroker;
import com.aerosync.events.EventSink;
import com.aerosync.events.EventTypes;
import com.aerosync.events.OperationalEventDto;
import com.aerosync.events.StreamParsing;
import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.DisruptionWorkflowService.ReportCommand;
import com.aerosync.security.AirportScope;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.aerosync.propagation.NetworkFixture.BOM_OPS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real-time delivery from the event table: airport filtering, replay after reconnect, no duplicates (C, D, E). */
class EventBrokerTest {

    private final NetworkFixture fx = new NetworkFixture().withDefaultNetwork();
    private final EventBroker broker = new EventBroker(fx.eventRepository, 20, 2000);

    /** A connected browser session. */
    static final class RecordingSink implements EventSink {
        final List<OperationalEventDto> events = new ArrayList<>();
        final List<String> controls = new ArrayList<>();
        final List<Map<String, Object>> controlData = new ArrayList<>();
        int heartbeats;
        boolean closed;
        boolean broken;

        @Override
        public void send(OperationalEventDto event) throws IOException {
            if (broken) {
                throw new IOException("connection reset");
            }
            events.add(event);
        }

        @Override
        public void control(String name, Map<String, Object> data) {
            controls.add(name);
            controlData.add(data);
        }

        @Override
        public void heartbeat() throws IOException {
            if (broken) {
                throw new IOException("connection reset");
            }
            heartbeats++;
        }

        @Override
        public void close() {
            closed = true;
        }

        List<String> types() {
            return events.stream().map(OperationalEventDto::type).toList();
        }

        Set<Long> ids() {
            Set<Long> ids = new java.util.HashSet<>();
            events.forEach(e -> ids.add(e.id()));
            return ids;
        }
    }

    private long report() {
        return fx.workflow.report(new ReportCommand(fx.id("AI101"), DisruptionType.AIRCRAFT_FAULT, 120, null, null,
                "broker"), BOM_OPS).disruption().getId();
    }

    @Test
    void eachOperatorSessionReceivesOnlyItsAirportsEvents() throws Exception {
        RecordingSink bom = new RecordingSink();
        RecordingSink blr = new RecordingSink();
        RecordingSink del = new RecordingSink();
        RecordingSink ccu = new RecordingSink();
        broker.subscribe(AirportScope.of("BOM"), null, bom);
        broker.subscribe(AirportScope.of("BLR"), null, blr);
        broker.subscribe(AirportScope.of("DEL"), null, del);
        broker.subscribe(AirportScope.of("CCU"), null, ccu);
        assertEquals(List.of("ready"), blr.controls);

        report();
        broker.dispatch();

        assertTrue(bom.types().contains(EventTypes.DISRUPTION_CREATED));
        assertFalse(blr.types().contains(EventTypes.DISRUPTION_CREATED), "created before BLR was involved");
        assertTrue(blr.types().contains(EventTypes.DISRUPTION_PROPAGATED));
        assertTrue(del.types().contains(EventTypes.DISRUPTION_PROPAGATED));
        // Pending proposals are announced to their own airport only.
        assertTrue(blr.events.stream().filter(e -> e.type().equals(EventTypes.PROPOSALS_GENERATED))
                .allMatch(e -> e.airport().equals("BLR")));
        assertTrue(bom.events.stream().filter(e -> e.type().equals(EventTypes.PROPOSALS_GENERATED))
                .allMatch(e -> e.airport().equals("BOM")));
        assertTrue(ccu.events.isEmpty(), "an unrelated airport receives nothing");
    }

    @Test
    void aDecisionAtBomReachesBlrAndDelSessionsWithoutAReload() throws Exception {
        long id = report();
        RecordingSink blr = new RecordingSink();
        RecordingSink del = new RecordingSink();
        broker.subscribe(AirportScope.of("BLR"), null, blr);
        broker.subscribe(AirportScope.of("DEL"), null, del);

        ResolutionProposal retime = fx.proposals(id, "BOM", ProposalStatus.PENDING).stream()
                .filter(p -> p.getActionType() == ProposalActionType.DELAY_ADJUSTMENT).findFirst().orElseThrow();
        fx.decisions.accept(retime.getId(), 0L, null, BOM_OPS);
        broker.dispatch();

        assertTrue(blr.types().contains(EventTypes.PROPOSAL_ACCEPTED));
        assertTrue(del.types().contains(EventTypes.PROPOSAL_ACCEPTED));
        OperationalEventDto accepted = blr.events.stream().filter(e -> e.type().equals(EventTypes.PROPOSAL_ACCEPTED))
                .findFirst().orElseThrow();
        assertEquals("BOM", accepted.airport());
        assertEquals("bom.ops", accepted.actor());
        // The recalculated proposals of each airport follow, to that airport only.
        assertTrue(blr.events.stream().anyMatch(e -> e.type().equals(EventTypes.PROPOSALS_GENERATED)
                && "BLR".equals(e.airport())));
        assertTrue(del.events.stream().noneMatch(e -> e.type().equals(EventTypes.PROPOSALS_GENERATED)
                && "BLR".equals(e.airport())));
    }

    @Test
    void aReconnectingClientGetsWhatItMissedOnceAndInOrder() throws Exception {
        RecordingSink first = new RecordingSink();
        EventBroker.Subscription subscription = broker.subscribe(AirportScope.of("BLR"), null, first);
        long id = report();
        broker.dispatch();
        long lastSeen = first.events.get(first.events.size() - 1).id();
        broker.unsubscribe(subscription.id());
        assertTrue(first.closed);

        // Changes while disconnected (delivered to the other sessions by the running broker).
        ResolutionProposal retime = fx.proposals(id, "BOM", ProposalStatus.PENDING).get(0);
        fx.decisions.accept(retime.getId(), 0L, null, BOM_OPS);
        broker.dispatch();

        RecordingSink second = new RecordingSink();
        broker.subscribe(AirportScope.of("BLR"), lastSeen, second);
        assertTrue(second.types().contains(EventTypes.PROPOSAL_ACCEPTED), "missed events are replayed");
        assertTrue(second.events.stream().allMatch(e -> e.id() > lastSeen), "nothing already processed");
        List<Long> order = second.events.stream().map(OperationalEventDto::id).toList();
        assertEquals(order.stream().sorted().toList(), order);
        assertEquals("ready", second.controls.get(second.controls.size() - 1));

        int before = second.events.size();
        broker.dispatch();
        broker.dispatch();
        assertEquals(before, second.events.size(), "no event is delivered twice");
    }

    @Test
    void replayIsAlsoFilteredByAirport() throws Exception {
        report();
        RecordingSink ccu = new RecordingSink();
        broker.subscribe(AirportScope.of("CCU"), 0L, ccu);
        assertTrue(ccu.events.isEmpty());
        RecordingSink hyd = new RecordingSink();
        broker.subscribe(AirportScope.of("HYD"), 0L, hyd);
        // HYD (hop 2, nothing to decide) only gets the disruption-wide events, no airport's proposals.
        assertTrue(hyd.types().contains(EventTypes.DISRUPTION_PROPAGATED));
        assertTrue(Set.of(EventTypes.DISRUPTION_PROPAGATED, EventTypes.DISRUPTION_STATUS_CHANGED,
                EventTypes.PROPAGATION_UPDATED).containsAll(hyd.types()), hyd.types().toString());
    }

    @Test
    void tooManyMissedEventsAskTheClientToReload() throws Exception {
        for (int i = 0; i < EventBroker.REPLAY_LIMIT + 20; i++) {
            fx.events.publish("TEST_EVENT", null, null, "BLR", null, "test", "event " + i, Map.of(), Set.of("BLR"));
        }
        broker.dispatch();
        RecordingSink late = new RecordingSink();
        broker.subscribe(AirportScope.of("BLR"), 1L, late);
        assertEquals(List.of("resync", "ready"), late.controls);
        assertTrue(late.events.isEmpty());
    }

    @Test
    void aBrokenConnectionIsDropped() throws Exception {
        RecordingSink sink = new RecordingSink();
        broker.subscribe(AirportScope.of("BOM"), null, sink);
        assertEquals(1, broker.subscriberCount());
        sink.broken = true;
        report();
        broker.dispatch();
        assertEquals(0, broker.subscriberCount());
        assertTrue(sink.closed);
    }

    @Test
    void visibilityIsTheIntersectionOfScopeAndAudience() {
        assertTrue(EventBroker.visibleTo(AirportScope.of("BLR"), Set.of("BOM", "BLR")));
        assertFalse(EventBroker.visibleTo(AirportScope.of("CCU"), Set.of("BOM", "BLR")));
        assertTrue(EventBroker.visibleTo(AirportScope.unrestricted(), Set.of("BOM")));
        assertFalse(EventBroker.visibleTo(AirportScope.of("BLR"), Set.of()));
    }

    @Test
    void subscribingToAnAirportOutsideTheScopeIsRefused() {
        assertThrows(AccessForbiddenException.class, () -> StreamParsing.narrowed(AirportScope.of("BOM"), "BLR"));
        assertThrows(AccessForbiddenException.class, () -> StreamParsing.narrowed(AirportScope.of("BOM"), "BOM,DEL"));
        assertEquals(Set.of("BOM"), StreamParsing.narrowed(AirportScope.of("BOM", "BLR"), "bom").airports());
        assertEquals(Set.of("BOM", "BLR"), StreamParsing.narrowed(AirportScope.of("BOM", "BLR"), null).airports());
    }

    @Test
    void theLastEventIdHeaderIsParsedDefensively() {
        assertEquals(42L, StreamParsing.eventId("42"));
        assertNull(StreamParsing.eventId(null));
        assertNull(StreamParsing.eventId(""));
        assertNull(StreamParsing.eventId("abc"));
        assertNull(StreamParsing.eventId("-5"));
    }

    @Test
    void heartbeatsKeepConnectionsAliveAndDropDeadOnes() throws Exception {
        RecordingSink alive = new RecordingSink();
        RecordingSink dead = new RecordingSink();
        broker.subscribe(AirportScope.of("BOM"), null, alive);
        broker.subscribe(AirportScope.of("BLR"), null, dead);
        dead.broken = true;
        StreamParsing.heartbeat(broker);
        assertEquals(1, alive.heartbeats);
        assertEquals(1, broker.subscriberCount());
    }
}
