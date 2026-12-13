package com.aerosync.flightstatus;

import com.aerosync.datasource.DataSourceMode;
import com.aerosync.datasource.DataSources;
import com.aerosync.exception.ExternalServiceException;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.OperationNotAvailableException;
import com.aerosync.ingestion.aviationstack.AviationstackException;
import com.aerosync.ingestion.aviationstack.AviationstackException.Kind;
import com.aerosync.model.ExternalFlightStatus;
import com.aerosync.model.IngestionRun;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static com.aerosync.ingestion.AviationstackSamples.answer;
import static com.aerosync.ingestion.AviationstackSamples.departure;
import static com.aerosync.ingestion.AviationstackSamples.flight;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Flight status: data-mode and key checks, storage without duplicates, cache,
 * throttle, monthly budget, rate limit and quota handling, plan limits.
 */
class FlightStatusServiceTest {

    private static final LocalDate DAY = LocalDate.parse("2026-11-18");

    private static String scheduled() {
        return answer(flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null));
    }

    private static String landed() {
        Map<String, Object> f = flight("AI101", "2026-11-18", "landed", "BOM", "DEL", "2026-11-18T09:35:00",
                "2026-11-18T10:10:00");
        departure(f).put("delay", 35);
        return answer(f);
    }

    @Test
    void storesTheStatusWithProvenanceAndUtcTimes() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(landed());

        FlightStatusService.Lookup lookup = fx.service.lookup(" ai101 ", DAY, true);

        assertEquals(FlightStatusService.Source.PROVIDER, lookup.source());
        assertEquals(1, lookup.records().size());
        ExternalFlightStatus row = lookup.records().get(0);
        assertEquals(DataSources.AVIATIONSTACK, row.getDataSource());
        assertEquals("AI101", row.getFlightIata());
        assertEquals("BOM", row.getDepartureIata());
        assertEquals("DEL", row.getArrivalIata());
        assertEquals(Instant.parse("2026-11-18T04:05:00Z"), row.getScheduledDeparture());
        assertEquals(Instant.parse("2026-11-18T04:40:00Z"), row.getActualDeparture());
        assertEquals(35, row.getDepartureDelayMinutes());
        assertNull(row.getActualArrival(), "not reported, not invented");
        assertEquals(fx.clock.instant(), row.getRetrievedAt());
        IngestionRun run = fx.runs.rows().get(0);
        assertEquals(DataSources.AVIATIONSTACK, run.getDataSource());
        assertEquals(FlightStatusService.FEED, run.getFeed());
        assertEquals(IngestionRun.Status.SUCCESS, run.getStatus());
        assertEquals(1, run.getApiCalls());
    }

    @Test
    void nothingIsFetchedInSyntheticMode() {
        FlightStatusFixture fx = new FlightStatusFixture(DataSourceMode.SYNTHETIC, FlightStatusFixture.settings(
                FlightStatusFixture.KEY, 5, false));
        fx.provider.answer(scheduled());
        OperationNotAvailableException ex = assertThrows(OperationNotAvailableException.class,
                () -> fx.service.lookup("AI101", DAY, true));
        assertTrue(ex.getMessage().contains("SYNTHETIC"));
        assertTrue(fx.provider.requests.isEmpty());
    }

    @Test
    void hybridModeFetches() {
        FlightStatusFixture fx = new FlightStatusFixture(DataSourceMode.HYBRID, FlightStatusFixture.settings(
                FlightStatusFixture.KEY, 5, false));
        fx.provider.answer(scheduled());
        assertEquals(1, fx.service.lookup("AI101", DAY, true).records().size());
    }

    @Test
    void withoutAKeyNothingIsFetched() {
        FlightStatusFixture fx = new FlightStatusFixture(DataSourceMode.LIVE, FlightStatusFixture.settings("", 5, false));
        OperationNotAvailableException ex = assertThrows(OperationNotAvailableException.class,
                () -> fx.service.lookup("AI101", DAY, true));
        assertTrue(ex.getMessage().contains("AVIATIONSTACK_API_KEY"));
        assertTrue(fx.provider.requests.isEmpty());
        assertEquals(false, fx.service.status().configured());
    }

    @Test
    void anInvalidFlightNumberIsRejectedBeforeAnyCall() {
        FlightStatusFixture fx = new FlightStatusFixture();
        for (String bad : new String[]{"", "A", "AI", "AI10101", "../flights", "AI 1O1"}) {
            assertThrows(InvalidRequestParameterException.class, () -> fx.service.lookup(bad, DAY, true), bad);
        }
        assertTrue(fx.provider.requests.isEmpty());
    }

    @Test
    void aFreshStoredStatusIsReusedAndAStaleOneRefetched() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(scheduled());
        fx.service.lookup("AI101", DAY, true);
        fx.clock.advance(Duration.ofMinutes(10));
        assertEquals(FlightStatusService.Source.CACHE, fx.service.lookup("AI101", DAY, true).source());
        assertEquals(1, fx.provider.requests.size());

        fx.clock.advance(Duration.ofMinutes(6));   // 16 min > 15 min TTL
        assertEquals(FlightStatusService.Source.PROVIDER, fx.service.lookup("AI101", DAY, true).source());
        assertEquals(2, fx.provider.requests.size());
    }

    @Test
    void aFinishedFlightIsNeverFetchedAgain() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(landed());
        fx.service.lookup("AI101", DAY, true);
        fx.clock.advance(Duration.ofDays(1));
        assertEquals(FlightStatusService.Source.CACHE, fx.service.lookup("AI101", DAY, true).source());
        assertEquals(1, fx.provider.requests.size());
    }

    @Test
    void aFinishedFlightOfAnEarlierDayDoesNotStandInForTheCurrentFlight() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(landed());
        fx.service.lookup("AI101", null, true);
        fx.clock.advance(Duration.ofMinutes(10));
        assertEquals(FlightStatusService.Source.CACHE, fx.service.lookup("AI101", null, true).source(),
                "within the cache TTL the stored answer is reused");

        fx.clock.advance(Duration.ofDays(1));
        fx.provider.answer(answer(flight("AI101", "2026-11-19", "scheduled", "BOM", "DEL", "2026-11-19T09:35:00",
                null)));
        FlightStatusService.Lookup current = fx.service.lookup("AI101", null, true);
        assertEquals(FlightStatusService.Source.PROVIDER, current.source(),
                "yesterday's landed flight must not hide today's flight from an undated lookup");
        assertEquals(2, fx.provider.requests.size());
        assertTrue(current.records().stream().anyMatch(r -> r.getFlightDate().equals(LocalDate.parse("2026-11-19"))));

        assertEquals(FlightStatusService.Source.CACHE, fx.service.lookup("AI101", DAY, true).source(),
                "a dated lookup of the finished flight is still answered from the store");
        assertEquals(2, fx.provider.requests.size());
    }

    @Test
    void repeatedLookupsUpdateOneRowAndDuplicatesInAnAnswerAreSkipped() {
        FlightStatusFixture fx = new FlightStatusFixture();
        Map<String, Object> first = flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null);
        Map<String, Object> copy = flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null);
        Map<String, Object> otherNumber = flight("AI102", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T12:00:00", null);
        Map<String, Object> noAirport = flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null);
        departure(noAirport).put("iata", null);
        fx.provider.answer(answer(first, copy, otherNumber, noAirport), landed());

        fx.service.lookup("AI101", DAY, true);
        assertEquals(1, fx.statuses.rows().size());
        IngestionRun firstRun = fx.runs.rows().get(0);
        assertEquals(4, firstRun.getRecordsFetched());
        assertEquals(1, firstRun.getRecordsInserted());
        assertEquals(3, firstRun.getRecordsSkipped());
        Instant firstSeen = fx.statuses.rows().get(0).getFirstRetrievedAt();

        fx.clock.advance(Duration.ofMinutes(20));
        fx.service.lookup("AI101", DAY, true);
        assertEquals(1, fx.statuses.rows().size(), "updated, not duplicated");
        ExternalFlightStatus row = fx.statuses.rows().get(0);
        assertEquals("landed", row.getFlightStatus());
        assertEquals(firstSeen, row.getFirstRetrievedAt());
        assertEquals(fx.clock.instant(), row.getRetrievedAt());
    }

    @Test
    void aViewerReadsWhatIsStoredButCausesNoRequest() {
        FlightStatusFixture fx = new FlightStatusFixture();
        FlightStatusService.Lookup lookup = fx.service.lookup("AI101", DAY, false);
        assertTrue(lookup.records().isEmpty());
        assertTrue(lookup.notes().get(0).contains("operations controller"));
        assertTrue(fx.provider.requests.isEmpty());
    }

    @Test
    void requestsAreThrottled() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(scheduled());
        fx.service.lookup("AI101", DAY, true);
        fx.clock.advance(Duration.ofMillis(300));
        fx.service.lookup("AI102", DAY, true);
        assertEquals(1, fx.sleeps.size());
        assertEquals(Duration.ofMillis(700), fx.sleeps.get(0));
    }

    @Test
    void theMonthlyBudgetIsEnforcedAcrossRestartsAndResetsNextMonth() {
        FlightStatusFixture fx = new FlightStatusFixture(DataSourceMode.LIVE,
                FlightStatusFixture.settings(FlightStatusFixture.KEY, 2, false));
        fx.provider.answer(scheduled());
        fx.service.lookup("AI101", DAY, true);
        fx.clock.advance(Duration.ofSeconds(2));
        fx.service.lookup("AI102", DAY, true);
        fx.clock.advance(Duration.ofSeconds(2));
        ExternalServiceException ex = assertThrows(ExternalServiceException.class,
                () -> fx.service.lookup("AI103", DAY, true));
        assertEquals("provider_budget_exhausted", ex.code());
        assertEquals(2, fx.provider.requests.size(), "the third request was not sent");
        assertEquals(2, fx.service.status().requestsThisMonth());

        fx.clock.set(Instant.parse("2026-12-01T00:00:01Z"));
        fx.service.lookup("AI103", null, true);
        assertEquals(3, fx.provider.requests.size());
    }

    @Test
    void aRateLimitBlocksFurtherRequestsUntilItEnds() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(new AviationstackException(Kind.RATE_LIMITED, "Aviationstack rate limit reached", 429,
                "rate_limit_reached", Duration.ofSeconds(60), 1), scheduled());
        ExternalServiceException first = assertThrows(ExternalServiceException.class,
                () -> fx.service.lookup("AI101", DAY, true));
        assertEquals("provider_rate_limited", first.code());
        assertEquals(Duration.ofSeconds(60), first.retryAfter());
        assertEquals(IngestionRun.Status.RATE_LIMITED, fx.runs.rows().get(0).getStatus());

        fx.clock.advance(Duration.ofSeconds(30));
        ExternalServiceException blocked = assertThrows(ExternalServiceException.class,
                () -> fx.service.lookup("AI101", DAY, true));
        assertEquals("provider_blocked", blocked.code());
        assertEquals(1, fx.provider.requests.size());
        assertTrue(fx.service.status().blockedUntil() != null);

        fx.clock.advance(Duration.ofSeconds(31));
        assertEquals(1, fx.service.lookup("AI101", DAY, true).records().size());
    }

    @Test
    void aUsedUpQuotaBlocksUntilTheNextMonth() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(new AviationstackException(Kind.QUOTA_EXHAUSTED, "monthly allowance used", 200,
                "usage_limit_reached", null, 1));
        assertThrows(ExternalServiceException.class, () -> fx.service.lookup("AI101", DAY, true));
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), fx.service.status().blockedUntil());
    }

    @Test
    void anInvalidKeyIsReportedAndNotRetriedImmediately() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(new AviationstackException(Kind.UNAUTHORIZED,
                "Aviationstack rejected the API key (check AVIATIONSTACK_API_KEY) [invalid_access_key]", 401,
                "invalid_access_key", null, 1));
        ExternalServiceException ex = assertThrows(ExternalServiceException.class,
                () -> fx.service.lookup("AI101", DAY, true));
        assertEquals("provider_unauthorized", ex.code());
        assertThrows(ExternalServiceException.class, () -> fx.service.lookup("AI101", DAY, true));
        assertEquals(1, fx.provider.requests.size());
        assertTrue(fx.service.status().lastError().contains("rejected the API key"));
    }

    @Test
    void historicalDatesNeedAPlanThatIncludesThem() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(scheduled());
        OperationNotAvailableException ex = assertThrows(OperationNotAvailableException.class,
                () -> fx.service.lookup("AI101", LocalDate.parse("2026-11-10"), true));
        assertTrue(ex.getMessage().contains("AVIATIONSTACK_HISTORICAL_ENABLED"));
        assertTrue(fx.provider.requests.isEmpty());

        FlightStatusFixture paid = new FlightStatusFixture(DataSourceMode.LIVE,
                FlightStatusFixture.settings(FlightStatusFixture.KEY, 5, true));
        paid.provider.answer(answer());
        paid.service.lookup("AI101", LocalDate.parse("2026-11-10"), true);
        assertEquals("AI101@2026-11-10", paid.provider.requests.get(0));
    }

    @Test
    void historicalDatesOlderThanTheProvidersWindowAreRefusedWithoutARequest() {
        FlightStatusFixture paid = new FlightStatusFixture(DataSourceMode.LIVE,
                FlightStatusFixture.settings(FlightStatusFixture.KEY, 5, true));
        paid.provider.answer(answer());
        OperationNotAvailableException ex = assertThrows(OperationNotAvailableException.class,
                () -> paid.service.lookup("AI101", LocalDate.parse("2026-08-01"), true));
        assertTrue(ex.getMessage().contains("90 days"), ex.getMessage());
        assertTrue(paid.provider.requests.isEmpty(), "no request spent on a date the provider no longer has");

        paid.service.lookup("AI101", LocalDate.parse("2026-08-20"), true);   // 90 days back is still inside
        assertEquals(List.of("AI101@2026-08-20"), paid.provider.requests);
    }

    @Test
    void concurrentLookupsOfTheSameFlightCostOneRequest() throws Exception {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(scheduled());
        AtomicReference<FlightStatusService.Lookup> second = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread[] waiting = new Thread[1];
        fx.provider.duringRequest = () -> {
            waiting[0] = new Thread(() -> {
                try {
                    second.set(fx.service.lookup("AI101", DAY, true));
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            waiting[0].start();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            // Hold the answer until the second lookup is queued behind the provider lock.
            while (waiting[0].getState() != Thread.State.BLOCKED && waiting[0].isAlive()
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        };

        FlightStatusService.Lookup first = fx.service.lookup("AI101", DAY, true);
        waiting[0].join(5000);

        assertNull(failure.get());
        assertEquals(FlightStatusService.Source.PROVIDER, first.source());
        assertEquals(FlightStatusService.Source.CACHE, second.get().source(), "answered from what the first stored");
        assertEquals(1, fx.provider.requests.size());
        assertEquals(1, fx.statuses.rows().size());
    }

    @Test
    void aRateLimitBlockSurvivesARestart() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(new AviationstackException(Kind.RATE_LIMITED, "Aviationstack rate limit reached", 429,
                "rate_limit_reached", Duration.ofSeconds(60), 1), scheduled());
        assertThrows(ExternalServiceException.class, () -> fx.service.lookup("AI101", DAY, true));

        FlightStatusService afterRestart = fx.restarted();
        fx.clock.advance(Duration.ofSeconds(10));
        ExternalServiceException blocked = assertThrows(ExternalServiceException.class,
                () -> afterRestart.lookup("AI101", DAY, true));
        assertEquals("provider_blocked", blocked.code());
        assertEquals(Instant.parse("2026-11-18T02:01:00Z"), afterRestart.status().blockedUntil());
        assertEquals("Aviationstack rate limit reached", afterRestart.status().lastError(), "the reason is kept too");
        assertEquals(1, fx.provider.requests.size(), "the restart did not spend a request that would fail");

        fx.clock.advance(Duration.ofSeconds(51));
        assertEquals(1, afterRestart.lookup("AI101", DAY, true).records().size());
        assertNull(afterRestart.status().blockedUntil());
    }

    @Test
    void aBlockThatEndedBeforeTheRestartIsNotReported() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(new AviationstackException(Kind.RATE_LIMITED, "Aviationstack rate limit reached", 429,
                "rate_limit_reached", Duration.ofSeconds(60), 1), scheduled());
        assertThrows(ExternalServiceException.class, () -> fx.service.lookup("AI101", DAY, true));
        fx.clock.advance(Duration.ofMinutes(5));
        FlightStatusService afterRestart = fx.restarted();
        assertNull(afterRestart.status().blockedUntil());
        assertNull(afterRestart.status().lastError());
        assertEquals(1, afterRestart.lookup("AI101", DAY, true).records().size());
    }

    @Test
    void aUsedUpQuotaStaysBlockedAfterARestart() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(new AviationstackException(Kind.QUOTA_EXHAUSTED, "monthly allowance used", 200,
                "usage_limit_reached", null, 1));
        assertThrows(ExternalServiceException.class, () -> fx.service.lookup("AI101", DAY, true));
        FlightStatusService afterRestart = fx.restarted();
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), afterRestart.status().blockedUntil());
        assertThrows(ExternalServiceException.class, () -> afterRestart.lookup("AI102", DAY, true));
        assertEquals(1, fx.provider.requests.size());
    }

    @Test
    void concurrentLookupsOnTwoBackendInstancesNeverExceedTheMonthlyBudget() throws Exception {
        FlightStatusFixture fx = new FlightStatusFixture(DataSourceMode.LIVE,
                FlightStatusFixture.settings(FlightStatusFixture.KEY, 3, false));
        fx.provider.answer(scheduled());
        // Two services over the same database: separate in-process locks, one shared request counter.
        List<FlightStatusService> instances = List.of(fx.service, fx.restarted());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(10);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<String>> results = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            FlightStatusService instance = instances.get(i % 2);
            String flight = "AI" + (110 + i);
            results.add(pool.submit(() -> {
                start.await();
                try {
                    instance.lookup(flight, DAY, true);
                    return "ok";
                } catch (ExternalServiceException ex) {
                    return ex.code();
                }
            }));
        }
        start.countDown();
        List<String> outcomes = new java.util.ArrayList<>();
        for (java.util.concurrent.Future<String> result : results) {
            outcomes.add(result.get(10, java.util.concurrent.TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertEquals(3, fx.provider.requests.size(), "no request beyond the budget was sent: " + outcomes);
        assertEquals(3, outcomes.stream().filter("ok"::equals).count());
        assertEquals(7, outcomes.stream().filter("provider_budget_exhausted"::equals).count(), outcomes.toString());
        assertEquals(3, fx.service.status().requestsThisMonth());
    }

    @Test
    void aRequestIsCountedEvenWhenStoringItsAnswerFails() {
        FlightStatusFixture fx = new FlightStatusFixture(DataSourceMode.LIVE,
                FlightStatusFixture.settings(FlightStatusFixture.KEY, 2, false));
        fx.provider.answer(scheduled());
        fx.statuses.failNextSave(new IllegalStateException("database unavailable"));
        assertThrows(IllegalStateException.class, () -> fx.service.lookup("AI101", DAY, true));
        assertEquals(1, fx.provider.requests.size());
        assertEquals(1, fx.service.status().requestsThisMonth(), "the sent request is counted although nothing was stored");

        fx.clock.advance(Duration.ofSeconds(2));
        fx.service.lookup("AI101", DAY, true);
        fx.clock.advance(Duration.ofSeconds(2));
        ExternalServiceException ex = assertThrows(ExternalServiceException.class,
                () -> fx.service.lookup("AI102", DAY, true));
        assertEquals("provider_budget_exhausted", ex.code());
        assertEquals(2, fx.provider.requests.size());
    }

    @Test
    void requestsRecordedBeforeTheCounterExistedStillCountThisMonth() {
        FlightStatusFixture fx = new FlightStatusFixture(DataSourceMode.LIVE,
                FlightStatusFixture.settings(FlightStatusFixture.KEY, 3, false));
        // Two requests this month recorded only in the run history (before the upgrade that added the counter).
        fx.recorder.record(DataSources.AVIATIONSTACK, FlightStatusService.FEED, Instant.parse("2026-11-05T06:00:00Z"),
                Instant.parse("2026-11-05T06:00:01Z"), IngestionRun.Status.SUCCESS,
                new com.aerosync.ingestion.IngestionCounts(), 2, null, null);
        assertEquals(2, fx.service.status().requestsThisMonth());
        fx.provider.answer(scheduled());
        fx.service.lookup("AI101", DAY, true);
        fx.clock.advance(Duration.ofSeconds(2));
        assertThrows(ExternalServiceException.class, () -> fx.service.lookup("AI102", DAY, true));
        assertEquals(1, fx.provider.requests.size());
        assertEquals(3, fx.service.status().requestsThisMonth());
    }

    @Test
    void pruningOldRunsKeepsThisMonthsAviationstackRequestsSoTheBudgetIsNotUnderCounted() {
        FlightStatusFixture fx = new FlightStatusFixture(DataSourceMode.LIVE,
                FlightStatusFixture.settings(FlightStatusFixture.KEY, 3, false));
        fx.provider.answer(scheduled());
        fx.clock.set(Instant.parse("2026-11-01T06:00:00Z"));
        fx.service.lookup("AI101", null, true);
        fx.clock.set(Instant.parse("2026-11-02T06:00:00Z"));
        fx.service.lookup("AI102", null, true);
        fx.recorder.record(DataSources.OPENSKY, "STATES", Instant.parse("2026-11-01T06:00:00Z"),
                Instant.parse("2026-11-01T06:00:01Z"), IngestionRun.Status.SUCCESS,
                new com.aerosync.ingestion.IngestionCounts(), 1, null, null);
        fx.recorder.record(DataSources.AVIATIONSTACK, FlightStatusService.FEED, Instant.parse("2026-10-25T06:00:00Z"),
                Instant.parse("2026-10-25T06:00:01Z"), IngestionRun.Status.SUCCESS,
                new com.aerosync.ingestion.IngestionCounts(), 1, null, null);

        fx.clock.set(Instant.parse("2026-11-20T06:00:00Z"));
        fx.recorder.prune(fx.clock.instant().minus(Duration.ofDays(14)));   // what the OpenSky job does

        assertTrue(fx.runs.rows().stream().noneMatch(r -> r.getDataSource().equals(DataSources.OPENSKY)),
                "other sources follow the general retention");
        assertTrue(fx.runs.rows().stream().noneMatch(r -> r.getStartedAt().isBefore(Instant.parse("2026-11-01T00:00:00Z"))),
                "last month's Aviationstack runs are not needed for this month's budget");
        assertEquals(2, fx.service.status().requestsThisMonth(), "both November requests still counted");
        fx.service.lookup("AI103", null, true);
        ExternalServiceException ex = assertThrows(ExternalServiceException.class,
                () -> fx.service.lookup("AI104", null, true));
        assertEquals("provider_budget_exhausted", ex.code());
    }

    @Test
    void aDateOfTodayUsesTheRealTimeEndpointAndFiltersByDate() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(answer(
                flight("AI101", "2026-11-17", "landed", "BOM", "DEL", "2026-11-17T09:35:00", "2026-11-17T09:40:00"),
                flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null)));
        FlightStatusService.Lookup lookup = fx.service.lookup("AI101", DAY, true);
        assertEquals("AI101", fx.provider.requests.get(0), "no flight_date sent");
        assertEquals(1, lookup.records().size());
        assertEquals(DAY, lookup.records().get(0).getFlightDate());
        assertEquals(2, fx.statuses.rows().size(), "both stored");
    }

    @Test
    void theStatusShowsTheBudgetButNeverTheKey() {
        FlightStatusFixture fx = new FlightStatusFixture();
        fx.provider.answer(scheduled());
        fx.service.lookup("AI101", DAY, true);
        FlightStatusService.FeedStatus status = fx.service.status();
        assertTrue(status.configured());
        assertEquals(1, status.requestsThisMonth());
        assertEquals(5, status.monthlyBudget());
        assertEquals(false, status.toString().contains(FlightStatusFixture.KEY));
        assertEquals(false, fx.service.settings().toString().contains(FlightStatusFixture.KEY));
        assertTrue(fx.runs.rows().stream().allMatch(r -> r.getErrorMessage() == null
                || !r.getErrorMessage().contains(FlightStatusFixture.KEY)));
    }
}
