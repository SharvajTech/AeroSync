package com.aerosync.flightstatus;

import com.aerosync.datasource.DataSourcePolicy;
import com.aerosync.datasource.DataSources;
import com.aerosync.exception.ExternalServiceException;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.OperationNotAvailableException;
import com.aerosync.ingestion.IngestionCounts;
import com.aerosync.ingestion.IngestionRunRecorder;
import com.aerosync.ingestion.RejectReason;
import com.aerosync.ingestion.aviationstack.AviationstackClient;
import com.aerosync.ingestion.aviationstack.AviationstackException;
import com.aerosync.ingestion.aviationstack.AviationstackFlight;
import com.aerosync.ingestion.aviationstack.AviationstackResponseParser;
import com.aerosync.ingestion.aviationstack.AviationstackSettings;
import com.aerosync.model.ExternalFlightStatus;
import com.aerosync.model.IngestionRun;
import com.aerosync.repository.ExternalFlightStatusRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Flight status from Aviationstack, stored in {@code external_flight_status}.
 *
 * <p>Aviationstack is a flight-information source (schedule, status, times,
 * delay); OpenSky stays the source of live aircraft positions. A lookup
 * never changes the operational network.</p>
 *
 * <ul>
 *   <li><b>Data mode:</b> the provider is only called in LIVE or HYBRID mode
 *       and only with {@code AVIATIONSTACK_API_KEY} set; SYNTHETIC mode makes
 *       no external call.</li>
 *   <li><b>Cache:</b> a stored status is reused for {@code cache-ttl} (a
 *       finished flight's status for good), so repeated lookups cost no
 *       request.</li>
 *   <li><b>Budget and throttle:</b> requests of this instance are serialized
 *       and at least {@code min-request-interval} apart. Every request,
 *       retries included, is reserved in {@link ProviderRequestBudget}
 *       (per calendar month, UTC) before it is sent, so the budget holds
 *       across restarts, backend instances and failures after the request. A
 *       rate limit or used-up quota blocks further calls until it ends.</li>
 *   <li><b>Plans:</b> {@code flight_date} (historical flights) is only sent
 *       when {@code historical-enabled} says the plan includes it.</li>
 *   <li><b>Times</b> are stored as UTC instants; the provider's local times
 *       are converted with each airport's time zone.</li>
 * </ul>
 */
@Service
public class FlightStatusService {

    public static final String FEED = "FLIGHT_STATUS";
    static final Pattern FLIGHT_IATA = Pattern.compile("^[A-Z0-9]{2}[0-9]{1,4}[A-Z]?$");
    /** Marks a run that blocks further requests until the given instant (survives restarts). */
    static final String BLOCK_PREFIX = "blocked_until=";
    /** After a rejected key, do not try again for this long. */
    static final Duration UNAUTHORIZED_BLOCK = Duration.ofMinutes(15);

    /** Waits for the throttle; replaced in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    public enum Source { CACHE, PROVIDER }

    /**
     * Result of a lookup.
     *
     * @param records    stored statuses for the flight (and date, when given), newest retrieval first
     * @param source     whether the provider was asked now or the store answered
     * @param notes      limits that applied (for example a stale cache because no request was allowed)
     */
    public record Lookup(String flightIata, LocalDate requestedDate, List<ExternalFlightStatus> records, Source source,
                         Instant retrievedAt, List<String> notes) {
    }

    /** Feed state for the system status page (no flight data). */
    public record FeedStatus(boolean enabled, boolean configured, boolean modeAllows, Instant lastSuccessAt,
                             Instant lastAttemptAt, String lastError, long requestsThisMonth, int monthlyBudget,
                             Instant blockedUntil, boolean historicalEnabled, Duration cacheTtl) {
    }

    private static final Logger log = LoggerFactory.getLogger(FlightStatusService.class);

    private final AviationstackClient client;
    private final ExternalFlightStatusRepository store;
    private final IngestionRunRecorder runs;
    private final ProviderRequestBudget budget;
    private final DataSourcePolicy policy;
    private final Clock clock;
    private final Sleeper sleeper;

    private final Object providerLock = new Object();
    private volatile Instant lastRequestAt;
    private volatile Instant lastSuccessAt;
    private volatile Instant lastAttemptAt;
    private volatile Instant blockedUntil;
    private volatile String lastError;

    @org.springframework.beans.factory.annotation.Autowired
    public FlightStatusService(AviationstackClient client, ExternalFlightStatusRepository store,
                               IngestionRunRecorder runs, ProviderRequestBudget budget, DataSourcePolicy policy,
                               Clock clock) {
        this(client, store, runs, budget, policy, clock, duration -> Thread.sleep(duration.toMillis()));
    }

    public FlightStatusService(AviationstackClient client, ExternalFlightStatusRepository store,
                               IngestionRunRecorder runs, ProviderRequestBudget budget, DataSourcePolicy policy,
                               Clock clock, Sleeper sleeper) {
        this.client = client;
        this.store = store;
        this.runs = runs;
        this.budget = budget;
        this.policy = policy;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    public AviationstackSettings settings() {
        return client.settings();
    }

    /** True when a provider request is possible at all (mode, switch and key); budget and blocks aside. */
    public boolean providerAvailable() {
        return policy.mode().ingestsExternalData() && settings().active();
    }

    /** Normalizes and validates an IATA flight number such as {@code AI101} or {@code 6E2134}. */
    public static String normalizeFlightIata(String flightIata) {
        String value = flightIata == null ? "" : flightIata.trim().replace(" ", "").toUpperCase(Locale.ROOT);
        if (!FLIGHT_IATA.matcher(value).matches()) {
            throw new InvalidRequestParameterException("flight must be an IATA flight number such as AI101");
        }
        return value;
    }

    /**
     * Status of a flight. Answers from the store when it is fresh; otherwise
     * asks the provider if {@code allowProviderCall}, else returns what is
     * stored with a note.
     *
     * @param date service date (departure-local), or null for the current flights
     */
    public Lookup lookup(String flightIata, LocalDate date, boolean allowProviderCall) {
        String flight = normalizeFlightIata(flightIata);
        Instant now = clock.instant();
        List<ExternalFlightStatus> cached = stored(flight, date, now);
        List<String> notes = new ArrayList<>();
        if (!cached.isEmpty() && cached.stream().allMatch(r -> fresh(r, date, now))) {
            return new Lookup(flight, date, cached, Source.CACHE, newest(cached), notes);
        }
        if (!allowProviderCall) {
            notes.add(cached.isEmpty() ? "Nothing stored for this flight; an operations controller can fetch it"
                    : "Stored status may be out of date; an operations controller can refresh it");
            return new Lookup(flight, date, cached, Source.CACHE, newest(cached), notes);
        }
        requireProvider();
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        LocalDate sendDate = null;
        if (date != null && date.isBefore(today.minusDays(1))) {
            if (!settings().historicalEnabled()) {
                throw new OperationNotAvailableException("Flights before " + today.minusDays(1) + " need Aviationstack's "
                        + "historical lookup (flight_date, Basic plan or above). Set AVIATIONSTACK_HISTORICAL_ENABLED=true "
                        + "only if your plan includes it.");
            }
            if (date.isBefore(today.minusDays(settings().historicalWindowDays()))) {
                throw new OperationNotAvailableException("Aviationstack keeps historical flights for about "
                        + settings().historicalWindowDays() + " days; " + date + " is older");
            }
            sendDate = date;
        }
        synchronized (providerLock) {
            // A concurrent lookup of the same flight may have refreshed it while this one waited.
            Instant current = clock.instant();
            List<ExternalFlightStatus> again = stored(flight, date, current);
            if (!again.isEmpty() && again.stream().allMatch(r -> fresh(r, date, current))) {
                return new Lookup(flight, date, again, Source.CACHE, newest(again), notes);
            }
            AviationstackResponseParser.Flights answer = fetch(flight, sendDate);
            Instant retrieved = clock.instant();
            store(flight, answer, retrieved);
            List<ExternalFlightStatus> records = stored(flight, date, retrieved);
            if (records.isEmpty()) {
                notes.add(date == null ? "Aviationstack returned no current flight " + flight
                        : "Aviationstack returned no flight " + flight + " on " + date
                        + (sendDate == null ? " (without a paid historical plan only current flights are returned)" : ""));
            }
            return new Lookup(flight, date, records, Source.PROVIDER, retrieved, notes);
        }
    }

    public FeedStatus status() {
        AviationstackSettings settings = settings();
        long used = settings.configured() ? requestsThisMonth(clock.instant()) : 0;
        Instant blocked = settings.configured() ? activeBlock(clock.instant()) : null;
        return new FeedStatus(settings.enabled(), settings.configured(), policy.mode().ingestsExternalData(),
                lastSuccessAt != null ? lastSuccessAt
                        : runs.latestSuccess(DataSources.AVIATIONSTACK, FEED).map(IngestionRun::getFinishedAt).orElse(null),
                lastAttemptAt, lastError, used, settings.monthlyRequestBudget(), blocked, settings.historicalEnabled(),
                settings.cacheTtl());
    }

    // ── Provider call ───────────────────────────────────────────────────────

    /**
     * Throws, with the reason, unless a provider request is possible at all (data mode, switch, key). Spends no
     * request; budget and blocks are checked when a request is about to be made.
     */
    public void requireProvider() {
        if (!policy.mode().ingestsExternalData()) {
            throw new OperationNotAvailableException("Flight status is not fetched in data mode " + policy.mode()
                    + " (generated demonstration data only)");
        }
        if (!settings().enabled()) {
            throw new OperationNotAvailableException("Aviationstack flight status is switched off "
                    + "(AVIATIONSTACK_ENABLED=false)");
        }
        if (!settings().configured()) {
            throw new OperationNotAvailableException("Aviationstack is not configured: set AVIATIONSTACK_API_KEY in the "
                    + "backend environment");
        }
    }

    /**
     * The block in force (rate limit, used-up quota, rejected key), or null. Blocks are also written to the run
     * table, so a restart does not forget them and spend a request that is certain to fail.
     */
    private Instant activeBlock(Instant now) {
        Instant block = blockedUntil;
        if (block == null) {
            IngestionRun latest = runs.latest(DataSources.AVIATIONSTACK, FEED).orElse(null);
            String details = latest == null ? null : latest.getDetails();
            if (details != null && details.startsWith(BLOCK_PREFIX)) {
                try {
                    block = Instant.parse(details.substring(BLOCK_PREFIX.length()).trim());
                    blockedUntil = block;
                    if (lastError == null && now.isBefore(block)) {
                        lastError = latest.getErrorMessage();   // the reason of a block still in force
                    }
                } catch (java.time.format.DateTimeParseException ex) {
                    block = null;
                }
            }
        }
        return block != null && now.isBefore(block) ? block : null;
    }

    /** Called with {@link #providerLock} held. */
    private AviationstackResponseParser.Flights fetch(String flight, LocalDate sendDate) {
        Instant current = clock.instant();
        Instant block = activeBlock(current);
        if (block != null) {
            throw new ExternalServiceException("provider_blocked", "Aviationstack is not asked again before "
                    + block + " (" + Objects.toString(lastError, "previous error") + ")",
                    Duration.between(current, block));
        }
        long used = requestsThisMonth(current);
        int monthly = settings().monthlyRequestBudget();
        if (used >= monthly) {
            throw budgetExhausted(monthly, current);
        }
        if (lastRequestAt != null) {
            Duration wait = Duration.between(current, lastRequestAt.plus(settings().minRequestInterval()));
            if (!wait.isNegative() && !wait.isZero()) {
                try {
                    sleeper.sleep(wait);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new ExternalServiceException("provider_unavailable", "Interrupted while waiting", null);
                }
            }
        }
        Instant started = clock.instant();
        lastRequestAt = started;
        lastAttemptAt = started;
        try {
            // Each request (retries included) is reserved, durably and atomically across instances, before it is sent.
            AviationstackResponseParser.Flights answer = client.fetchFlights(flight, sendDate, () -> {
                Instant at = clock.instant();
                return budget.tryReserve(DataSources.AVIATIONSTACK, monthOf(at), monthly,
                        () -> runs.apiCallsSince(DataSources.AVIATIONSTACK, FEED, startOfMonth(at)));
            });
            lastSuccessAt = clock.instant();
            lastError = null;
            return answer;
        } catch (AviationstackException ex) {
            lastError = ex.getMessage();
            Instant finished = clock.instant();
            if (ex.kind() == AviationstackException.Kind.BUDGET_EXHAUSTED) {
                if (ex.attempts() > 0) {
                    runs.record(DataSources.AVIATIONSTACK, FEED, started, finished, IngestionRun.Status.FAILED,
                            new IngestionCounts(), ex.attempts(), null, ex.getMessage(), null);
                }
                log.warn("event=aviationstack_budget_exhausted budget={} sent_attempts={}", monthly, ex.attempts());
                throw budgetExhausted(monthly, finished);
            }
            Duration retry = switch (ex.kind()) {
                case RATE_LIMITED -> ex.retryAfter();
                case QUOTA_EXHAUSTED -> Duration.between(finished, startOfNextMonth(finished));
                case UNAUTHORIZED -> UNAUTHORIZED_BLOCK;
                default -> null;
            };
            if (retry != null) {
                blockedUntil = finished.plus(retry);
            }
            runs.record(DataSources.AVIATIONSTACK, FEED, started, finished,
                    ex.kind() == AviationstackException.Kind.RATE_LIMITED
                            || ex.kind() == AviationstackException.Kind.QUOTA_EXHAUSTED
                            ? IngestionRun.Status.RATE_LIMITED : IngestionRun.Status.FAILED,
                    new IngestionCounts(), Math.max(ex.attempts(), 1), null, ex.getMessage(),
                    retry == null ? null : BLOCK_PREFIX + blockedUntil);
            log.warn("event=ingestion_run source={} feed={} status=FAILED kind={} http_status={} attempts={} "
                    + "error=\"{}\"", DataSources.AVIATIONSTACK, FEED, ex.kind(), ex.httpStatus(), ex.attempts(),
                    ex.getMessage());
            throw new ExternalServiceException(code(ex.kind()), ex.getMessage(), retry);
        }
    }

    private static ExternalServiceException budgetExhausted(int monthly, Instant now) {
        return new ExternalServiceException("provider_budget_exhausted", "The Aviationstack budget of " + monthly
                + " requests this month is used (AVIATIONSTACK_MONTHLY_REQUEST_BUDGET)",
                Duration.between(now, startOfNextMonth(now)));
    }

    private static String code(AviationstackException.Kind kind) {
        return switch (kind) {
            case BUDGET_EXHAUSTED -> "provider_budget_exhausted";
            case UNAUTHORIZED -> "provider_unauthorized";
            case RATE_LIMITED -> "provider_rate_limited";
            case QUOTA_EXHAUSTED -> "provider_quota_exhausted";
            case PLAN_RESTRICTED -> "provider_plan_restricted";
            case REJECTED -> "provider_rejected";
            case INVALID_RESPONSE -> "provider_invalid_response";
            case UNAVAILABLE -> "provider_unavailable";
        };
    }

    /** Reserved requests this month; before the month's counter exists, the requests recorded in the run history. */
    private long requestsThisMonth(Instant now) {
        return budget.used(DataSources.AVIATIONSTACK, monthOf(now))
                .orElseGet(() -> runs.apiCallsSince(DataSources.AVIATIONSTACK, FEED, startOfMonth(now)));
    }

    static LocalDate monthOf(Instant now) {
        return now.atZone(ZoneOffset.UTC).toLocalDate().withDayOfMonth(1);
    }

    static Instant startOfMonth(Instant now) {
        ZonedDateTime utc = now.atZone(ZoneOffset.UTC);
        return utc.toLocalDate().withDayOfMonth(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    static Instant startOfNextMonth(Instant now) {
        ZonedDateTime utc = now.atZone(ZoneOffset.UTC);
        return utc.toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    // ── Store ───────────────────────────────────────────────────────────────

    /** Upserts every usable record of the answer (one row per flight, date and departure airport). */
    private void store(String flight, AviationstackResponseParser.Flights answer, Instant now) {
        Instant started = lastAttemptAt == null ? now : lastAttemptAt;
        IngestionCounts counts = new IngestionCounts();
        counts.addFetched(answer.flights().size() + answer.malformed());
        counts.addMalformed(answer.malformed());
        Map<String, AviationstackFlight> unique = new LinkedHashMap<>();
        for (AviationstackFlight record : answer.flights()) {
            if (record.departure() == null || record.departure().iata() == null) {
                counts.addSkipped(RejectReason.MISSING_AIRPORT);
                continue;
            }
            if (record.flightDate() == null) {
                counts.addSkipped(RejectReason.INVALID_TIMES);
                continue;
            }
            if (record.flightIata() != null && !record.flightIata().equals(flight)) {
                counts.addSkipped(RejectReason.OTHER_FLIGHT);
                continue;
            }
            String key = record.flightDate() + "/" + record.departure().iata();
            if (unique.putIfAbsent(key, record) != null) {
                counts.addSkipped(RejectReason.DUPLICATE_LEG);
            }
        }
        for (AviationstackFlight record : unique.values()) {
            ExternalFlightStatus row = store.findByDataSourceAndFlightIataAndFlightDateAndDepartureIata(
                    DataSources.AVIATIONSTACK, flight, record.flightDate(), record.departure().iata()).orElse(null);
            boolean created = row == null;
            if (created) {
                row = ExternalFlightStatus.builder().dataSource(DataSources.AVIATIONSTACK).flightIata(flight)
                        .flightDate(record.flightDate()).departureIata(record.departure().iata())
                        .firstRetrievedAt(now).build();
            }
            boolean changed = apply(row, record);
            row.setRetrievedAt(now);
            store.save(row);
            if (created) {
                counts.addInserted();
            } else if (changed) {
                counts.addUpdated();
            } else {
                counts.addUnchanged();
            }
        }
        runs.record(DataSources.AVIATIONSTACK, FEED, started, clock.instant(), IngestionRun.Status.SUCCESS, counts,
                Math.max(client.callsLastOperation(), 1), null, null);
        log.info("event=ingestion_run source={} feed={} status=SUCCESS flight={} fetched={} inserted={} updated={} "
                + "unchanged={} skipped={}", DataSources.AVIATIONSTACK, FEED, flight, counts.fetched(),
                counts.inserted(), counts.updated(), counts.unchanged(), counts.skipped());
    }

    /** Copies the provider's values (nulls included: a field the provider no longer sends is not kept). */
    private static boolean apply(ExternalFlightStatus row, AviationstackFlight record) {
        AviationstackFlight.Leg dep = record.departure();
        AviationstackFlight.Leg arr = record.arrival();
        String warnings = record.warnings().isEmpty() ? null : truncate(String.join("; ", record.warnings()), 1000);
        Object[] before = snapshot(row);
        row.setArrivalIata(arr == null ? null : arr.iata());
        row.setAirlineIata(record.airlineIata() == null ? null : truncate(record.airlineIata(), 3));
        row.setFlightStatus(record.flightStatus() == null ? null : truncate(record.flightStatus(), 20));
        row.setScheduledDeparture(dep.scheduled());
        row.setEstimatedDeparture(dep.estimated());
        row.setActualDeparture(dep.actual());
        row.setDepartureDelayMinutes(dep.delayMinutes());
        row.setDepartureTimezone(dep.timezone() == null ? null : truncate(dep.timezone(), 64));
        row.setScheduledArrival(arr == null ? null : arr.scheduled());
        row.setEstimatedArrival(arr == null ? null : arr.estimated());
        row.setActualArrival(arr == null ? null : arr.actual());
        row.setArrivalDelayMinutes(arr == null ? null : arr.delayMinutes());
        row.setArrivalTimezone(arr == null || arr.timezone() == null ? null : truncate(arr.timezone(), 64));
        row.setAircraftRegistration(record.aircraftRegistration() == null ? null
                : truncate(record.aircraftRegistration(), 16));
        row.setAircraftIcao24(record.aircraftIcao24() != null && record.aircraftIcao24().matches("[0-9a-f]{6}")
                ? record.aircraftIcao24() : null);
        row.setAircraftType(record.aircraftIata() == null ? null : truncate(record.aircraftIata(), 10));
        row.setWarnings(warnings);
        return !java.util.Arrays.equals(before, snapshot(row));
    }

    private static Object[] snapshot(ExternalFlightStatus row) {
        return new Object[]{row.getArrivalIata(), row.getAirlineIata(), row.getFlightStatus(),
                row.getScheduledDeparture(), row.getEstimatedDeparture(), row.getActualDeparture(),
                row.getDepartureDelayMinutes(), row.getDepartureTimezone(), row.getScheduledArrival(),
                row.getEstimatedArrival(), row.getActualArrival(), row.getArrivalDelayMinutes(),
                row.getArrivalTimezone(), row.getAircraftRegistration(), row.getAircraftIcao24(),
                row.getAircraftType(), row.getWarnings()};
    }

    private List<ExternalFlightStatus> stored(String flight, LocalDate date, Instant now) {
        List<ExternalFlightStatus> rows;
        if (date != null) {
            rows = store.findByDataSourceAndFlightIataAndFlightDate(DataSources.AVIATIONSTACK, flight, date);
        } else {
            LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
            rows = store.findByDataSourceAndFlightIataAndFlightDateBetween(DataSources.AVIATIONSTACK, flight,
                    today.minusDays(1), today.plusDays(1));
        }
        List<ExternalFlightStatus> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.comparing(ExternalFlightStatus::getFlightDate).reversed()
                .thenComparing(ExternalFlightStatus::getDepartureIata));
        return sorted;
    }

    /**
     * Finished flights with their outcome are final; anything else is reused for the cache TTL only. An undated
     * lookup asks for the current flight, so a finished flight of an earlier (UTC) day is not final for it.
     */
    private boolean fresh(ExternalFlightStatus row, LocalDate requestedDate, Instant now) {
        boolean finalState = row.finished()
                && ("cancelled".equals(row.getFlightStatus()) || row.getActualDeparture() != null)
                && (requestedDate != null || !row.getFlightDate().isBefore(LocalDate.ofInstant(now, ZoneOffset.UTC)));
        return finalState || !row.getRetrievedAt().plus(settings().cacheTtl()).isBefore(now);
    }

    private static Instant newest(List<ExternalFlightStatus> rows) {
        return rows.stream().map(ExternalFlightStatus::getRetrievedAt).max(Comparator.naturalOrder()).orElse(null);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
