package com.aerosync.flightstatus;

import com.aerosync.datasource.DataSourceMode;
import com.aerosync.datasource.DataSourcePolicy;
import com.aerosync.ingestion.IngestionRunRecorder;
import com.aerosync.ingestion.aviationstack.AviationstackClient;
import com.aerosync.ingestion.aviationstack.AviationstackException;
import com.aerosync.ingestion.aviationstack.AviationstackResponseParser;
import com.aerosync.ingestion.aviationstack.AviationstackSettings;
import com.aerosync.model.ExternalFlightStatus;
import com.aerosync.model.IngestionRun;
import com.aerosync.repository.ExternalFlightStatusRepository;
import com.aerosync.repository.IngestionRunRepository;
import com.aerosync.testsupport.InMemoryRepository;
import com.aerosync.testsupport.TestClock;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.UUID;

/**
 * A {@link FlightStatusService} over in-memory stores and a scripted
 * Aviationstack (no HTTP), with a movable clock.
 */
public final class FlightStatusFixture {

    public static final String KEY = "fixture-key-never-logged";

    /** Answers in order (the last one repeats): a JSON body or an {@link AviationstackException}. */
    public static final class ScriptedAviationstack extends AviationstackClient {
        private final Deque<Object> answers = new ArrayDeque<>();
        public final List<String> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        /** Runs while a request is "in flight" (before the answer is returned), for concurrency tests. */
        public volatile Runnable duringRequest;

        ScriptedAviationstack(AviationstackSettings settings) {
            super(settings, HttpClient.newHttpClient(), duration -> { });
        }

        public ScriptedAviationstack answer(Object... next) {
            answers.clear();
            answers.addAll(List.of(next));
            return this;
        }

        /** One scripted answer is one request: the permit is asked first, as the real client does per attempt. */
        @Override
        public AviationstackResponseParser.Flights fetchFlights(String flightIata, LocalDate flightDate,
                                                                RequestPermit permit) {
            if (!permit.acquire()) {
                throw new AviationstackException(AviationstackException.Kind.BUDGET_EXHAUSTED, "budget used up", 0,
                        null, null, 0);
            }
            requests.add(flightIata + (flightDate == null ? "" : "@" + flightDate));
            Runnable hook = duringRequest;
            if (hook != null) {
                duringRequest = null;
                hook.run();
            }
            Object next = answers.size() > 1 ? answers.poll() : answers.peek();
            if (next == null) {
                throw new IllegalStateException("no scripted answer");
            }
            if (next instanceof AviationstackException ex) {
                throw ex;
            }
            return AviationstackResponseParser.parseFlights((String) next, settings().timestampsAreLocal());
        }

        @Override
        public int callsLastOperation() {
            return 1;
        }
    }

    public final TestClock clock = new TestClock(Instant.parse("2026-11-18T02:00:00Z"));
    public final InMemoryRepository<ExternalFlightStatus, UUID> statuses =
            InMemoryRepository.of(ExternalFlightStatus::getStatusId, s -> s.setStatusId(UUID.randomUUID()));
    public final InMemoryRepository<IngestionRun, UUID> runs =
            InMemoryRepository.of(IngestionRun::getRunId, r -> r.setRunId(UUID.randomUUID()));
    public final List<Duration> sleeps = java.util.Collections.synchronizedList(new ArrayList<>());
    public final ScriptedAviationstack provider;
    public final IngestionRunRecorder recorder;
    public final FlightStatusService service;
    /**
     * The durable monthly counter, shared by every service built from this fixture (restarts and other backend
     * instances). Reservations are atomic, like the conditional UPDATE of {@code JdbcProviderRequestBudget}.
     */
    public static final class InMemoryRequestBudget implements ProviderRequestBudget {
        private final Map<String, Long> counts = new HashMap<>();
        public final AtomicInteger refused = new AtomicInteger();

        @Override
        public synchronized boolean tryReserve(String dataSource, LocalDate periodStart, int budget,
                                               LongSupplier usedBeforeCounter) {
            String key = dataSource + "/" + periodStart;
            long used = counts.computeIfAbsent(key, k -> Math.max(0, usedBeforeCounter.getAsLong()));
            if (used >= budget) {
                refused.incrementAndGet();
                return false;
            }
            counts.put(key, used + 1);
            return true;
        }

        @Override
        public synchronized OptionalLong used(String dataSource, LocalDate periodStart) {
            Long used = counts.get(dataSource + "/" + periodStart);
            return used == null ? OptionalLong.empty() : OptionalLong.of(used);
        }
    }

    public final InMemoryRequestBudget budget = new InMemoryRequestBudget();
    private final DataSourceMode mode;

    public FlightStatusFixture() {
        this(DataSourceMode.LIVE, settings(KEY, 5, false));
    }

    public FlightStatusFixture(DataSourceMode mode, AviationstackSettings settings) {
        statuses.query("findByDataSourceAndFlightIataAndFlightDate", (rows, a) -> rows.stream()
                .filter(s -> s.getDataSource().equals(a[0]) && s.getFlightIata().equals(a[1])
                        && s.getFlightDate().equals(a[2])).toList());
        statuses.query("findByDataSourceAndFlightIataAndFlightDateBetween", (rows, a) -> rows.stream()
                .filter(s -> s.getDataSource().equals(a[0]) && s.getFlightIata().equals(a[1])
                        && !s.getFlightDate().isBefore((LocalDate) a[2]) && !s.getFlightDate().isAfter((LocalDate) a[3]))
                .toList());
        statuses.query("findByDataSourceAndFlightIataAndFlightDateAndDepartureIata", (rows, a) -> rows.stream()
                .filter(s -> s.getDataSource().equals(a[0]) && s.getFlightIata().equals(a[1])
                        && s.getFlightDate().equals(a[2]) && s.getDepartureIata().equals(a[3])).findFirst());
        runs.query("deleteOlderThan", (rows, a) -> runs.removeIf(r -> r.getStartedAt().isBefore((Instant) a[0])
                && (!((java.util.Collection<?>) a[1]).contains(r.getDataSource())
                    || r.getStartedAt().isBefore((Instant) a[2]))));
        runs.query("sumApiCallsSince", (rows, a) -> rows.stream()
                .filter(r -> r.getDataSource().equals(a[0]) && r.getFeed().equals(a[1])
                        && !r.getStartedAt().isBefore((Instant) a[2]))
                .mapToLong(IngestionRun::getApiCalls).sum());
        runs.query("findFirstByDataSourceAndFeedOrderByStartedAtDesc", (rows, a) -> rows.stream()
                .filter(r -> r.getDataSource().equals(a[0]) && r.getFeed().equals(a[1]))
                .max(Comparator.comparing(IngestionRun::getStartedAt)));
        runs.query("findFirstByDataSourceAndFeedAndStatusOrderByStartedAtDesc", (rows, a) -> rows.stream()
                .filter(r -> r.getDataSource().equals(a[0]) && r.getFeed().equals(a[1]) && r.getStatus() == a[2])
                .max(Comparator.comparing(IngestionRun::getStartedAt)));
        this.mode = mode;
        provider = new ScriptedAviationstack(settings);
        recorder = new IngestionRunRecorder(runs.as(IngestionRunRepository.class));
        service = restarted();
    }

    /** A new service over the same stores and provider, as after a backend restart (no in-memory state). */
    public FlightStatusService restarted() {
        return new FlightStatusService(provider, statuses.as(ExternalFlightStatusRepository.class), recorder, budget,
                new DataSourcePolicy(mode), clock, sleeps::add);
    }

    public static AviationstackSettings settings(String key, int budget, boolean historical) {
        return new AviationstackSettings(true, null, key, Duration.ofSeconds(2), Duration.ofSeconds(5), 2,
                Duration.ofMillis(100), Duration.ofMillis(500), budget, Duration.ofSeconds(1), Duration.ofMinutes(15),
                historical, true);
    }
}
