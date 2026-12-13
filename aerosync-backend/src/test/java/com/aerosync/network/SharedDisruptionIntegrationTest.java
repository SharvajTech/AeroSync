package com.aerosync.network;

import com.aerosync.model.AppUser;
import com.aerosync.model.DependencyType;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.UserRole;
import com.aerosync.repository.FlightInstanceRepository;
import com.aerosync.security.JwtFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Stage 5 end to end through HTTP, the real services and the database: a
 * Mumbai disruption shared with Bangalore and Delhi over the actual
 * connected-flight graph, per-airport decisions by independently
 * authenticated operators, backend authorization, conflicts, and the event
 * stream that keeps the sessions in sync.
 *
 * <p>The workflow commits in its own transactions (decisions must be durable
 * before anyone is told about them), so this class does not use the
 * roll-back-per-test transaction of its parent: the data is committed and
 * wiped after every test. It has its own Spring context (and so its own
 * in-memory database).</p>
 *
 * <pre>
 *   BOM -AI101(03:00-04:45)-> BLR -AI102(05:30-08:15)-> DEL -AI103(09:00-11:00)-> HYD -AI104-> MAA
 *   (one aircraft, VT-S5A, 35 min minimum turnaround: 10 min slack at BLR and at DEL)
 *   AI201 BOM-CCU and AI901 BLR-DEL share airports with the chain but have no dependency.
 * </pre>
 */
@TestPropertySource(properties = {
        // Same database settings as application-test.properties, plus a lock
        // timeout that leaves room for a concurrent decision to wait its turn.
        "spring.datasource.url=jdbc:h2:mem:aerosync-shared-${random.uuid};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
                + "DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=MONTH,YEAR,DAY,HOUR,MINUTE,SECOND,VALUE,KEY,USER;"
                + "DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000;INIT=CREATE DOMAIN IF NOT EXISTS JSONB AS JSON",
        "aerosync.propagation.enabled=true",
        "aerosync.propagation.max-depth=2",
        "aerosync.events.poll-millis=200"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SharedDisruptionIntegrationTest extends OperationalNetworkTestSupport {

    private static final Duration WAIT = Duration.ofSeconds(15);

    @Autowired
    WebApplicationContext context;

    @Autowired
    JwtFilter jwtFilter;

    @Autowired
    DataSource dataSource;

    @Autowired
    FlightInstanceRepository flightInstances;

    MockMvc mvc;
    AppUser bomOps;
    AppUser blrOps;
    AppUser delOps;
    AppUser ccuOps;
    AppUser hydOps;
    AppUser bomViewer;
    FlightInstance ai101;
    FlightInstance ai102;
    FlightInstance ai103;

    private final List<MvcResult> streams = new ArrayList<>();

    /** Reads the responses only (the application's own JSON settings apply to what it writes). */
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(jwtFilter).build();
        insertReferenceAirports();
        aircraft("VT-S5A");
        aircraft("VT-S5B");
        aircraft("VT-S5C");
        ai101 = flight("AI101", "BOM", "BLR", DAY, 3, 0, 105, "VT-S5A");
        ai102 = flight("AI102", "BLR", "DEL", DAY, 5, 30, 165, "VT-S5A");
        ai103 = flight("AI103", "DEL", "HYD", DAY, 9, 0, 120, "VT-S5A");
        FlightInstance ai104 = flight("AI104", "HYD", "MAA", DAY, 12, 0, 75, "VT-S5A");
        flight("AI201", "BOM", "CCU", DAY, 6, 30, 150, "VT-S5B");
        flight("AI901", "BLR", "DEL", DAY, 6, 0, 165, "VT-S5C");
        dependency(ai101, ai102, DependencyType.AIRCRAFT_ROTATION, 0.95, 35, Map.of("station", "BLR"));
        dependency(ai102, ai103, DependencyType.AIRCRAFT_ROTATION, 0.95, 35, Map.of("station", "DEL"));
        dependency(ai103, ai104, DependencyType.AIRCRAFT_ROTATION, 0.95, 35, Map.of("station", "HYD"));

        bomOps = user("s5.bom.ops", UserRole.OPERATIONS_CONTROLLER, true, "BOM");
        blrOps = user("s5.blr.ops", UserRole.OPERATIONS_CONTROLLER, true, "BLR");
        delOps = user("s5.del.ops", UserRole.OPERATIONS_CONTROLLER, true, "DEL");
        ccuOps = user("s5.ccu.ops", UserRole.OPERATIONS_CONTROLLER, true, "CCU");
        hydOps = user("s5.hyd.ops", UserRole.OPERATIONS_CONTROLLER, true, "HYD");
        bomViewer = user("s5.bom.viewer", UserRole.OPERATIONS_VIEWER, true, "BOM");
    }

    @AfterEach
    void closeStreamsAndWipe() throws SQLException {
        for (MvcResult stream : streams) {
            try {
                stream.getRequest().getAsyncContext().complete();
            } catch (RuntimeException ignored) {
                // already closed
            }
        }
        streams.clear();
        // Everything this test committed (H2 only: the test profile database).
        try (Connection connection = dataSource.getConnection()) {
            List<String> tables = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT TABLE_SCHEMA, TABLE_NAME FROM INFORMATION_SCHEMA.TABLES "
                         + "WHERE LOWER(TABLE_SCHEMA) = 'public' AND TABLE_TYPE = 'BASE TABLE'")) {
                while (rows.next()) {
                    tables.add('"' + rows.getString(1) + "\".\"" + rows.getString(2) + '"');
                }
            }
            assertFalse(tables.isEmpty(), "no tables found to clean up");
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET REFERENTIAL_INTEGRITY FALSE");
                try {
                    for (String table : tables) {
                        statement.execute("DELETE FROM " + table);
                    }
                } finally {
                    statement.execute("SET REFERENTIAL_INTEGRITY TRUE");
                }
            }
        }
    }

    // ── A. two-hop propagation over the real graph ─────────────────────────

    @Test
    void aMumbaiDisruptionReachesBangaloreAndDelhiAndStopsAtTwoHops() throws Exception {
        long id = body(report(bomOps, ai101, 120, "s5-it-a")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.workflow").value("NETWORK"))
                .andExpect(jsonPath("$.flight_number").value("AI101"))
                .andExpect(jsonPath("$.flight_id").value(ai101.getFlightId().toString()))
                .andExpect(jsonPath("$.origin_airport").value("BOM"))
                .andExpect(jsonPath("$.reported_by").value("s5.bom.ops"))
                .andExpect(jsonPath("$.propagation_status").value("COMPLETE"))
                .andExpect(jsonPath("$.propagation_max_depth").value(2))
                .andExpect(jsonPath("$.airports[*].airport", contains("BOM", "BLR", "DEL")))
                .andExpect(jsonPath("$.airports[*].hop", contains(0, 1, 2)))
                .andExpect(jsonPath("$.my_hop").value(0))).path("id").asLong();

        // Only the flights linked by dependencies, in hop order; AI104 would be hop 3.
        as(delOps, get("/api/disruptions/" + id + "/propagation"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.max_depth").value(2))
                .andExpect(jsonPath("$.root_flight_id").value(ai101.getFlightId().toString()))
                .andExpect(jsonPath("$.flights[*].flight_number", contains("AI101", "AI102", "AI103")))
                .andExpect(jsonPath("$.flights[*].hop", contains(0, 1, 2)))
                .andExpect(jsonPath("$.flights[*].expected_delay_minutes", contains(120, 110, 100)))
                .andExpect(jsonPath("$.flights[2].parent_flight_id").value(ai102.getFlightId().toString()))
                .andExpect(jsonPath("$.edges", hasSize(2)))
                .andExpect(jsonPath("$.edges[*].type", everyItem(is("AIRCRAFT_ROTATION"))));

        // Every involved airport sees the same record with its own hop ...
        as(blrOps, get("/api/disruptions").param("view", "summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(id))
                .andExpect(jsonPath("$[0].my_hop").value(1));
        as(delOps, get("/api/disruptions/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.my_hop").value(2))
                .andExpect(jsonPath("$.origin_airport").value("BOM"));
        // ... and airports that are not reached through the graph see nothing,
        // although CCU shares BOM with AI201 and HYD is AI103's destination.
        as(ccuOps, get("/api/disruptions").param("view", "summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        as(ccuOps, get("/api/disruptions/" + id)).andExpect(status().isNotFound());
        as(hydOps, get("/api/disruptions/" + id + "/propagation")).andExpect(status().isNotFound());
    }

    // ── B. each airport decides its own proposals; decisions flow downstream ─

    @Test
    void eachAirportDecidesIndependentlyAndDownstreamProposalsFollowUpstreamDecisions() throws Exception {
        long id = reportedDisruption();

        List<JsonNode> bom = proposals(bomOps, id);
        List<JsonNode> blr = proposals(blrOps, id);
        List<JsonNode> del = proposals(delOps, id);
        assertOnly(bom, "BOM", 0);
        assertOnly(blr, "BLR", 1);
        assertOnly(del, "DEL", 2);
        for (List<JsonNode> list : List.of(bom, blr, del)) {
            assertTrue(list.stream().allMatch(p -> p.path("status").asText().equals("PENDING")),
                    "nothing is decided automatically");
            assertTrue(list.stream().allMatch(p -> p.path("can_decide").asBoolean()));
            assertTrue(list.stream().allMatch(p -> p.path("upstream_decisions").isEmpty()));
        }
        JsonNode bomRetime = find(bom, "DELAY_ADJUSTMENT", "PENDING");
        JsonNode blrRetimeBefore = find(blr, "DELAY_ADJUSTMENT", "PENDING");

        // Mumbai accepts. Accepting is not executing: the flight is unchanged.
        decide(bomOps, bomRetime, "accept", "Hold AI101 for the fault rectification")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.decided_by").value("s5.bom.ops"))
                .andExpect(jsonPath("$.executed_at").doesNotExist());
        assertEquals(0, delayOf(ai101), "accepting does not change the flight");

        // Bangalore's pending proposals were re-generated with Mumbai's decision
        // as an input and are still pending: Mumbai did not approve them.
        blr = proposals(blrOps, id);
        assertEquals("SUPERSEDED", byId(blr, blrRetimeBefore.path("id").asLong()).path("status").asText());
        JsonNode blrRetime = find(blr, "DELAY_ADJUSTMENT", "PENDING");
        assertTrue(blrRetime.path("revision").asInt() > blrRetimeBefore.path("revision").asInt());
        assertEquals(List.of(bomRetime.path("id").asLong()), upstreamIds(blrRetime));
        // Delhi sees Mumbai's decision too, Mumbai's pending proposals stay private.
        del = proposals(delOps, id);
        assertEquals(List.of(bomRetime.path("id").asLong()), upstreamIds(find(del, "DELAY_ADJUSTMENT", "PENDING")));
        assertTrue(del.stream().filter(p -> !p.path("airport").asText().equals("DEL"))
                .allMatch(p -> p.path("status").asText().equals("ACCEPTED") && !p.path("can_decide").asBoolean()));

        // Bangalore accepts its own; Delhi's proposal is still Delhi's decision.
        decide(blrOps, blrRetime, "accept", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
        del = proposals(delOps, id);
        JsonNode delRetime = find(del, "DELAY_ADJUSTMENT", "PENDING");
        assertEquals(List.of(bomRetime.path("id").asLong(), blrRetime.path("id").asLong()), upstreamIds(delRetime));

        // Delhi rejects; a reason is mandatory and the rejection is kept.
        decide(delOps, delRetime, "reject", " ")
                .andExpect(status().isBadRequest());
        decide(delOps, delRetime, "reject", "Slot at DEL cannot move; rebook onward passengers instead")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.decision_reason")
                        .value("Slot at DEL cannot move; rebook onward passengers instead"));

        // Upstream decisions are untouched by a downstream rejection.
        assertEquals("ACCEPTED", byId(proposals(bomOps, id), bomRetime.path("id").asLong()).path("status").asText());
        assertEquals("ACCEPTED", byId(proposals(blrOps, id), blrRetime.path("id").asLong()).path("status").asText());

        // Delhi's history holds all three decisions; Mumbai's only its own.
        JsonNode delHistory = body(as(delOps, get("/api/disruptions/" + id + "/history").param("size", "50"))
                .andExpect(status().isOk()));
        List<String> decisions = new ArrayList<>();
        delHistory.path("items").forEach(d -> decisions.add(d.path("airport").asText() + ":" + d.path("decision").asText()));
        assertTrue(decisions.containsAll(List.of("BOM:ACCEPTED", "BLR:ACCEPTED", "DEL:REJECTED")), decisions.toString());
        JsonNode bomHistory = body(as(bomOps, get("/api/disruptions/" + id + "/history")).andExpect(status().isOk()));
        bomHistory.path("items").forEach(d -> assertEquals("BOM", d.path("airport").asText()));

        // Execution is a separate, explicit step by the airport's controller.
        decide(bomOps, byId(proposals(bomOps, id), bomRetime.path("id").asLong()), "execute", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXECUTED"))
                .andExpect(jsonPath("$.executed_by").value("s5.bom.ops"));
        assertEquals(120, delayOf(ai101), "the executed re-time is written to the shared flight record");
    }

    // ── D. authorization at the API ────────────────────────────────────────

    @Test
    void operatorsCannotActOutsideTheirAirports() throws Exception {
        long id = reportedDisruption();
        JsonNode bomRetime = find(proposals(bomOps, id), "DELAY_ADJUSTMENT", "PENDING");
        String accept = "/api/proposals/" + bomRetime.path("id").asLong() + "/accept";
        String body = "{\"version\": " + bomRetime.path("version").asLong() + "}";

        as(blrOps, post(accept).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        as(bomViewer, post(accept).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        as(ccuOps, post(accept).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound());
        mvc.perform(post(accept).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        // Nothing was decided by the refused calls.
        assertEquals("PENDING", byId(proposals(bomOps, id), bomRetime.path("id").asLong()).path("status").asText());

        // Bangalore cannot regenerate Mumbai's proposals or report on a Mumbai flight.
        as(blrOps, post("/api/disruptions/" + id + "/proposals/generate").param("airport", "BOM"))
                .andExpect(status().isForbidden());
        report(blrOps, ai101, 30, "s5-it-d-blr").andExpect(status().isForbidden());
        report(bomViewer, ai101, 30, "s5-it-d-viewer").andExpect(status().isForbidden());
        // A viewer reads but cannot decide.
        as(bomViewer, get("/api/disruptions/" + id + "/proposals"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].can_decide", everyItem(is(false))));

        // The event stream only covers airports in the user's scope.
        as(bomOps, get("/api/events/stream").param("airports", "BLR").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/events/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isUnauthorized());
    }

    // ── E. idempotency, stale versions, concurrent decisions ───────────────

    @Test
    void retriesAndConcurrentDecisionsAreSafe() throws Exception {
        long id = body(report(bomOps, ai101, 120, "s5-it-e").andExpect(status().isCreated())).path("id").asLong();
        // The same report again (a retry) returns the same disruption.
        report(bomOps, ai101, 120, "s5-it-e")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));
        as(bomOps, get("/api/disruptions").param("view", "summary"))
                .andExpect(jsonPath("$", hasSize(1)));

        JsonNode bomRetime = find(proposals(bomOps, id), "DELAY_ADJUSTMENT", "PENDING");
        String accept = "/api/proposals/" + bomRetime.path("id").asLong() + "/accept";

        // A decision needs the version the operator saw.
        as(bomOps, post(accept).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        as(bomOps, post(accept).contentType(MediaType.APPLICATION_JSON).content("{\"version\": 7}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("version_conflict"));

        // Two operators of the same airport decide at the same moment: one wins.
        AppUser secondBomOps = user("s5.bom.ops2", UserRole.OPERATIONS_CONTROLLER, true, "BOM");
        String body = "{\"version\": " + bomRetime.path("version").asLong() + "}";
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (AppUser operator : List.of(bomOps, secondBomOps)) {
                Callable<Integer> call = () -> {
                    start.await();
                    return as(operator, post(accept).contentType(MediaType.APPLICATION_JSON).content(body))
                            .andReturn().getResponse().getStatus();
                };
                results.add(pool.submit(call));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
            statuses.sort(Integer::compareTo);
            assertEquals(List.of(200, 409), statuses);
        } finally {
            pool.shutdownNow();
        }
        JsonNode accepted = byId(proposals(bomOps, id), bomRetime.path("id").asLong());
        assertEquals("ACCEPTED", accepted.path("status").asText());
        JsonNode history = body(as(bomOps, get("/api/disruptions/" + id + "/history")));
        long acceptances = 0;
        for (JsonNode decision : history.path("items")) {
            if (decision.path("proposal_id").asLong() == bomRetime.path("id").asLong()
                    && decision.path("decision").asText().equals("ACCEPTED")) {
                acceptances++;
            }
        }
        assertEquals(1, acceptances, "one decision recorded, not two");

        // A proposal replaced by a newer one cannot be decided any more.
        JsonNode superseded = proposals(blrOps, id).stream()
                .filter(p -> p.path("airport").asText().equals("BLR") && p.path("status").asText().equals("SUPERSEDED"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("BLR's first revision should be superseded"));
        decide(blrOps, superseded, "accept", null)
                .andExpect(status().isConflict());

        // Executing twice applies the change once.
        JsonNode current = byId(proposals(bomOps, id), bomRetime.path("id").asLong());
        decide(bomOps, current, "execute", null).andExpect(status().isOk());
        decide(bomOps, current, "execute", null).andExpect(status().isConflict());
        assertEquals(120, delayOf(ai101));
    }

    // ── C. three operator sessions kept in sync by the event stream ─────────

    @Test
    void threeOperatorSessionsSeeTheSameDisruptionAndDecisionsLive() throws Exception {
        MvcResult bomStream = openStream(bomOps, null);
        MvcResult blrStream = openStream(blrOps, null);
        MvcResult delStream = openStream(delOps, null);
        MvcResult ccuStream = openStream(ccuOps, null);

        long id = reportedDisruption();
        awaitEvent(bomStream, "DISRUPTION_CREATED", id);
        JsonNode blrPropagated = awaitEvent(blrStream, "DISRUPTION_PROPAGATED", id);
        awaitEvent(delStream, "DISRUPTION_PROPAGATED", id);
        awaitEvent(blrStream, "PROPOSALS_GENERATED", id);
        awaitEvent(delStream, "PROPOSALS_GENERATED", id);

        JsonNode bomRetime = find(proposals(bomOps, id), "DELAY_ADJUSTMENT", "PENDING");
        decide(bomOps, bomRetime, "accept", null).andExpect(status().isOk());
        JsonNode acceptedAtBom = awaitEvent(bomStream, "PROPOSAL_ACCEPTED", id);
        JsonNode acceptedAtBlr = awaitEvent(blrStream, "PROPOSAL_ACCEPTED", id);
        JsonNode acceptedAtDel = awaitEvent(delStream, "PROPOSAL_ACCEPTED", id);
        // One persisted event, delivered to every session with the same id.
        assertEquals(acceptedAtBom.path("id").asLong(), acceptedAtBlr.path("id").asLong());
        assertEquals(acceptedAtBom.path("id").asLong(), acceptedAtDel.path("id").asLong());
        assertEquals(bomRetime.path("id").asLong(), acceptedAtBlr.path("proposal_id").asLong());
        // Bangalore is told that its proposals were replaced.
        awaitEvent(blrStream, "PROPOSALS_SUPERSEDED", id);

        // Calcutta is not involved and never hears about it.
        Thread.sleep(500);
        assertTrue(operationalEvents(ccuStream).stream().noneMatch(e -> e.path("disruption_id").asLong() == id),
                "CCU received events of a disruption it cannot see");
        // Bangalore never receives Mumbai's internal proposal batch.
        assertTrue(operationalEvents(blrStream).stream().noneMatch(e -> e.path("type").asText()
                .equals("PROPOSALS_GENERATED") && e.path("airport").asText().equals("BOM")));

        // Every event a session received is in the database (activity).
        JsonNode activity = body(as(blrOps, get("/api/activity").param("size", "100")).andExpect(status().isOk()));
        Set<Long> persisted = new TreeSet<>();
        activity.path("items").forEach(e -> persisted.add(e.path("id").asLong()));
        for (JsonNode event : operationalEvents(blrStream)) {
            assertTrue(persisted.contains(event.path("id").asLong()), "event " + event + " is not in the activity");
        }

        // A reconnecting session resumes after the last event it processed and
        // receives what it missed, with the same ids (so it can de-duplicate).
        MvcResult resumed = openStream(blrOps, blrPropagated.path("id").asLong());
        JsonNode replayed = awaitEvent(resumed, "PROPOSAL_ACCEPTED", id);
        assertEquals(acceptedAtBlr.path("id").asLong(), replayed.path("id").asLong());
        assertTrue(operationalEvents(resumed).stream()
                .allMatch(e -> e.path("id").asLong() > blrPropagated.path("id").asLong()));
        assertFalse(operationalEvents(resumed).isEmpty());
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private ResultActions as(AppUser user, MockHttpServletRequestBuilder builder) throws Exception {
        return mvc.perform(builder.header("Authorization", bearer(user)));
    }

    private ResultActions report(AppUser user, FlightInstance flight, int delay, String key) throws Exception {
        String json = "{\"flight_id\": \"" + flight.getFlightId() + "\", \"type\": \"AIRCRAFT_FAULT\", "
                + "\"delay_minutes\": " + delay + ", \"idempotency_key\": \"" + key + "\"}";
        return as(user, post("/api/disruptions").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private long reportedDisruption() throws Exception {
        return body(report(bomOps, ai101, 120, "s5-it-" + System.nanoTime()).andExpect(status().isCreated()))
                .path("id").asLong();
    }

    private ResultActions decide(AppUser user, JsonNode proposal, String action, String reason) throws Exception {
        StringBuilder json = new StringBuilder("{\"version\": ").append(proposal.path("version").asLong());
        if (reason != null) {
            json.append(", \"reason\": ").append(objectMapper.writeValueAsString(reason));
        }
        json.append('}');
        return as(user, post("/api/proposals/" + proposal.path("id").asLong() + "/" + action)
                .contentType(MediaType.APPLICATION_JSON).content(json.toString()));
    }

    private JsonNode body(ResultActions actions) throws Exception {
        return objectMapper.readTree(actions.andReturn().getResponse().getContentAsByteArray());
    }

    private List<JsonNode> proposals(AppUser user, long disruptionId) throws Exception {
        JsonNode array = body(as(user, get("/api/disruptions/" + disruptionId + "/proposals"))
                .andExpect(status().isOk()));
        List<JsonNode> list = new ArrayList<>();
        array.forEach(list::add);
        return list;
    }

    private static void assertOnly(List<JsonNode> proposals, String airport, int hop) {
        assertFalse(proposals.isEmpty(), airport + " should have proposals");
        for (JsonNode p : proposals) {
            assertEquals(airport, p.path("airport").asText(), "only the airport's own pending proposals: " + p);
            assertEquals(hop, p.path("hop").asInt());
            assertTrue(p.path("id").asLong() > 0);
            assertFalse(p.path("reason").asText().isBlank());
            assertFalse(p.path("affected_flight_ids").isEmpty());
            assertTrue(p.hasNonNull("created_at"));
        }
        assertTrue(proposals.stream().anyMatch(p -> p.path("action_type").asText().equals("DELAY_ADJUSTMENT")),
                airport + " should be offered a re-time");
    }

    private static JsonNode find(List<JsonNode> proposals, String actionType, String status) {
        return proposals.stream()
                .filter(p -> p.path("action_type").asText().equals(actionType) && p.path("status").asText().equals(status))
                .findFirst() // the API lists an airport's proposals newest first
                .orElseThrow(() -> new AssertionError("No " + status + " " + actionType + " in " + proposals));
    }

    private static JsonNode byId(List<JsonNode> proposals, long id) {
        return proposals.stream().filter(p -> p.path("id").asLong() == id).findFirst()
                .orElseThrow(() -> new AssertionError("Proposal " + id + " not visible in " + proposals));
    }

    private static List<Long> upstreamIds(JsonNode proposal) {
        List<Long> ids = new ArrayList<>();
        proposal.path("upstream_decisions").forEach(d -> ids.add(d.path("proposal_id").asLong()));
        return ids;
    }

    private int delayOf(FlightInstance flight) {
        Integer delay = flightInstances.findById(flight.getFlightId()).orElseThrow().getDelayMinutes();
        return delay == null ? 0 : delay;
    }

    // Server-Sent Events read from the (asynchronous) MockMvc response.

    private MvcResult openStream(AppUser user, Long lastEventId) throws Exception {
        MockHttpServletRequestBuilder builder = get("/api/events/stream").accept(MediaType.TEXT_EVENT_STREAM);
        if (lastEventId != null) {
            builder = builder.header("Last-Event-ID", String.valueOf(lastEventId));
        }
        MvcResult result = as(user, builder).andExpect(request().asyncStarted()).andReturn();
        streams.add(result);
        awaitFrame(result, frame -> "ready".equals(frame.event()), "ready");
        return result;
    }

    record Frame(String id, String event, String data) {
    }

    private static List<Frame> frames(MvcResult stream) {
        String text;
        try {
            text = stream.getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        String normalized = text.replace("\r\n", "\n");
        List<String> blocks = new ArrayList<>(List.of(normalized.split("\n\n")));
        if (!normalized.endsWith("\n\n") && !blocks.isEmpty()) {
            blocks.remove(blocks.size() - 1); // still being written
        }
        List<Frame> frames = new ArrayList<>();
        for (String block : blocks) {
            String id = null;
            String event = null;
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith("id:")) {
                    id = line.substring(3).trim();
                } else if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    data.append(line.substring(5));
                }
            }
            if (event != null || id != null || !data.isEmpty()) {
                frames.add(new Frame(id, event, data.toString()));
            }
        }
        return frames;
    }

    private List<JsonNode> operationalEvents(MvcResult stream) throws Exception {
        List<JsonNode> events = new ArrayList<>();
        for (Frame frame : frames(stream)) {
            if ("operational-event".equals(frame.event()) && !frame.data().isBlank()) {
                events.add(objectMapper.readTree(frame.data()));
            }
        }
        return events;
    }

    private static Frame awaitFrame(MvcResult stream, Predicate<Frame> wanted, String what) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            for (Frame frame : frames(stream)) {
                if (wanted.test(frame)) {
                    return frame;
                }
            }
            Thread.sleep(25);
        }
        fail("No '" + what + "' frame within " + WAIT + ": "
                + stream.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return null;
    }

    private JsonNode awaitEvent(MvcResult stream, String type, long disruptionId) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            for (JsonNode event : operationalEvents(stream)) {
                if (type.equals(event.path("type").asText()) && event.path("disruption_id").asLong() == disruptionId) {
                    assertNotEquals(0L, event.path("id").asLong());
                    return event;
                }
            }
            Thread.sleep(25);
        }
        fail("No " + type + " event for disruption " + disruptionId + " within " + WAIT + ": "
                + stream.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return null;
    }
}
