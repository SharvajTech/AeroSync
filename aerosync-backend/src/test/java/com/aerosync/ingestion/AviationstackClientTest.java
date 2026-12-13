package com.aerosync.ingestion;

import com.aerosync.ingestion.StubHttpServer.Reply;
import com.aerosync.ingestion.aviationstack.AviationstackClient;
import com.aerosync.ingestion.aviationstack.AviationstackException;
import com.aerosync.ingestion.aviationstack.AviationstackException.Kind;
import com.aerosync.ingestion.aviationstack.AviationstackResponseParser;
import com.aerosync.ingestion.aviationstack.AviationstackSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static com.aerosync.ingestion.AviationstackSamples.answer;
import static com.aerosync.ingestion.AviationstackSamples.error;
import static com.aerosync.ingestion.AviationstackSamples.flight;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Aviationstack client against a local stand-in of the API: request
 * shape, error mapping (invalid key, rate limit, quota, plan), retries,
 * timeouts and that the key never appears in an error. Nothing leaves the
 * machine.
 */
class AviationstackClientTest {

    private static final String KEY = "test-key-0123456789-never-logged";
    private static final String OK = answer(flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL",
            "2026-11-18T09:35:00", null));

    private StubHttpServer server;
    private final List<Duration> sleeps = new ArrayList<>();

    @BeforeEach
    void start() {
        server = new StubHttpServer();
        sleeps.clear();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private AviationstackClient client(String key, int attempts, Duration timeout) {
        AviationstackSettings settings = new AviationstackSettings(true, server.url() + "/v1", key,
                Duration.ofSeconds(2), timeout, attempts, Duration.ofMillis(100), Duration.ofMillis(300), 100,
                Duration.ZERO, Duration.ofMinutes(15), false, true);
        return new AviationstackClient(settings, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
                sleeps::add);
    }

    private AviationstackClient client() {
        return client(KEY, 2, Duration.ofSeconds(2));
    }

    private static void assertKeyNotIn(AviationstackException ex) {
        assertFalse(ex.getMessage().contains(KEY), ex.getMessage());
        assertFalse(ex.getMessage().contains("127.0.0.1"), "no request URL: " + ex.getMessage());
    }

    @Test
    void aBaseUrlThatIsNotAnHttpUrlIsRefusedAtStartupWithoutTheKey() {
        // A malformed URL used to fail only at request time, with the whole request URL (key included) in the
        // exception message that the default error handling logs.
        for (String bad : List.of("api.aviationstack.com/v1", "ftp://api.aviationstack.com/v1",
                "https://api.aviationstack.com/v1 x", "https:///v1")) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> new AviationstackSettings(true, bad, KEY, Duration.ofSeconds(2), Duration.ofSeconds(2), 1,
                            Duration.ofMillis(100), Duration.ofMillis(300), 100, Duration.ZERO,
                            Duration.ofMinutes(15), false, true), bad);
            assertFalse(ex.getMessage().contains(KEY), ex.getMessage());
            assertTrue(ex.getMessage().contains("aerosync.aviationstack.base-url"), ex.getMessage());
        }
    }

    @Test
    void looksUpAFlightByIataNumberWithTheDocumentedParameters() {
        server.on("/v1/flights", Reply.of(200, OK));
        AviationstackResponseParser.Flights flights = client().fetchFlights("AI101", null);
        assertEquals(1, flights.flights().size());
        String query = server.received("/v1/flights").get(0).query();
        assertTrue(query.startsWith("access_key=" + KEY + "&flight_iata=AI101"), query);
        assertFalse(query.contains("flight_date"), "historical parameter only when asked for");
        assertTrue(query.contains("limit=25"));
    }

    @Test
    void sendsTheFlightDateOnlyWhenGiven() {
        server.on("/v1/flights", Reply.of(200, OK));
        client().fetchFlights("AI101", LocalDate.parse("2026-11-10"));
        assertTrue(server.received("/v1/flights").get(0).query().contains("flight_date=2026-11-10"));
    }

    @Test
    void withoutAKeyNothingIsSent() {
        AviationstackException ex = assertThrows(AviationstackException.class,
                () -> client("", 2, Duration.ofSeconds(2)).fetchFlights("AI101", null));
        assertEquals(Kind.UNAUTHORIZED, ex.kind());
        assertEquals(0, server.received().size());
    }

    @Test
    void anInvalidKeyIsReportedWithoutTheKey() {
        server.on("/v1/flights", Reply.of(401, error("invalid_access_key",
                "You have not supplied a valid API Access Key. access_key=" + KEY)));
        AviationstackException ex = assertThrows(AviationstackException.class, () -> client().fetchFlights("AI101", null));
        assertEquals(Kind.UNAUTHORIZED, ex.kind());
        assertEquals("invalid_access_key", ex.apiCode());
        assertEquals(1, server.received().size(), "not retried");
        assertKeyNotIn(ex);
    }

    @Test
    void anErrorInsideA200AnswerIsAnErrorToo() {
        server.on("/v1/flights", Reply.of(200, "{\"error\":{\"code\":104,\"type\":\"usage_limit_reached\","
                + "\"info\":\"Your monthly usage limit has been reached.\"}}"));
        AviationstackException ex = assertThrows(AviationstackException.class, () -> client().fetchFlights("AI101", null));
        assertEquals(Kind.QUOTA_EXHAUSTED, ex.kind());
    }

    @Test
    void aRateLimitCarriesTheWaitAndIsNotRetried() {
        server.on("/v1/flights", Reply.of(429, error("rate_limit_reached", "Too many requests"))
                .header("Retry-After", "42"));
        AviationstackException ex = assertThrows(AviationstackException.class, () -> client().fetchFlights("AI101", null));
        assertEquals(Kind.RATE_LIMITED, ex.kind());
        assertEquals(Duration.ofSeconds(42), ex.retryAfter());
        assertEquals(1, server.received().size());
        assertTrue(sleeps.isEmpty());
    }

    @Test
    void aRateLimitWithoutRetryAfterWaitsADefault() {
        server.on("/v1/flights", Reply.of(429, ""));
        AviationstackException ex = assertThrows(AviationstackException.class, () -> client().fetchFlights("AI101", null));
        assertEquals(Kind.RATE_LIMITED, ex.kind());
        assertEquals(Duration.ofMinutes(1), ex.retryAfter());
    }

    @Test
    void aPlanWithoutTheFunctionIsReportedAsAPlanRestriction() {
        server.on("/v1/flights", Reply.of(403, error("function_access_restricted",
                "The current subscription plan does not support this API function.")));
        AviationstackException ex = assertThrows(AviationstackException.class,
                () -> client().fetchFlights("AI101", LocalDate.parse("2026-11-01")));
        assertEquals(Kind.PLAN_RESTRICTED, ex.kind());
    }

    @Test
    void serverErrorsAreRetriedWithBackoffThenReportedUnavailable() {
        server.on("/v1/flights", Reply.of(503, ""), Reply.of(502, ""), Reply.of(500, ""));
        AviationstackException ex = assertThrows(AviationstackException.class,
                () -> client(KEY, 3, Duration.ofSeconds(2)).fetchFlights("AI101", null));
        assertEquals(Kind.UNAVAILABLE, ex.kind());
        assertEquals(3, ex.attempts());
        assertEquals(List.of(Duration.ofMillis(100), Duration.ofMillis(200)), sleeps);
        assertKeyNotIn(ex);
    }

    @Test
    void everyAttemptIncludingRetriesAsksThePermitBeforeItIsSent() {
        server.on("/v1/flights", Reply.of(503, ""), Reply.of(200, OK));
        java.util.concurrent.atomic.AtomicInteger permits = new java.util.concurrent.atomic.AtomicInteger();
        AviationstackClient client = client(KEY, 3, Duration.ofSeconds(2));
        assertEquals(1, client.fetchFlights("AI101", null, () -> {
            assertEquals(permits.get(), server.received().size(), "the permit is asked before the request is sent");
            permits.incrementAndGet();
            return true;
        }).flights().size());
        assertEquals(2, permits.get());
        assertEquals(2, server.received().size());
    }

    @Test
    void aRetryTheBudgetRefusesIsNotSent() {
        server.on("/v1/flights", Reply.of(503, ""), Reply.of(200, OK));
        java.util.concurrent.atomic.AtomicInteger permits = new java.util.concurrent.atomic.AtomicInteger(1);
        AviationstackException ex = assertThrows(AviationstackException.class,
                () -> client(KEY, 3, Duration.ofSeconds(2)).fetchFlights("AI101", null,
                        () -> permits.getAndDecrement() > 0));
        assertEquals(Kind.BUDGET_EXHAUSTED, ex.kind());
        assertEquals(1, ex.attempts(), "only the first request was sent");
        assertEquals(1, server.received().size());
        assertKeyNotIn(ex);
    }

    @Test
    void aTransientErrorFollowedBySuccessIsFine() {
        server.on("/v1/flights", Reply.of(500, ""), Reply.of(200, OK));
        AviationstackClient client = client();
        assertEquals(1, client.fetchFlights("AI101", null).flights().size());
        assertEquals(2, client.callsLastOperation(), "both requests count against the quota");
    }

    @Test
    void aTimeoutIsUnavailableAndDoesNotLeakTheUrl() {
        server.on("/v1/flights", Reply.of(200, OK).delayed(1500));
        AviationstackException ex = assertThrows(AviationstackException.class,
                () -> client(KEY, 1, Duration.ofMillis(200)).fetchFlights("AI101", null));
        assertEquals(Kind.UNAVAILABLE, ex.kind());
        assertKeyNotIn(ex);
    }

    @Test
    void aMalformedSuccessAnswerIsInvalid() {
        server.on("/v1/flights", Reply.of(200, "<html>maintenance</html>"));
        AviationstackException ex = assertThrows(AviationstackException.class, () -> client().fetchFlights("AI101", null));
        assertEquals(Kind.INVALID_RESPONSE, ex.kind());
    }

    @Test
    void settingsNeverPrintTheKey() {
        assertFalse(client().settings().toString().contains(KEY));
        assertTrue(client().settings().toString().contains("apiKey=(set)"));
    }
}
