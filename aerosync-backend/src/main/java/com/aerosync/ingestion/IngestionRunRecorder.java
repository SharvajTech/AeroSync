package com.aerosync.ingestion;

import com.aerosync.datasource.DataSources;
import com.aerosync.model.IngestionRun;
import com.aerosync.repository.IngestionRunRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;

/** Persists the outcome of every ingestion attempt (table {@code ingestion_runs}). */
@Service
public class IngestionRunRecorder {

    private static final int MAX_ERROR_LENGTH = 500;
    private static final int MAX_DETAILS_LENGTH = 1000;
    /**
     * Sources with a monthly request budget counted from this table (calendar month, UTC). Their runs are kept for
     * the whole month, whatever the general retention, or the budget would be under-counted after pruning.
     */
    static final Set<String> MONTHLY_BUDGET_SOURCES = Set.of(DataSources.AVIATIONSTACK);

    private final IngestionRunRepository repository;

    public IngestionRunRecorder(IngestionRunRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public IngestionRun record(String dataSource, String feed, Instant startedAt, Instant finishedAt,
                               IngestionRun.Status status, IngestionCounts counts, int apiCalls,
                               Integer rateLimitRemaining, String errorMessage) {
        return record(dataSource, feed, startedAt, finishedAt, status, counts, apiCalls, rateLimitRemaining,
                errorMessage, counts.skipDetails());
    }

    /** As above, with explicit {@code details} (for example a block that must survive a restart). */
    @Transactional
    public IngestionRun record(String dataSource, String feed, Instant startedAt, Instant finishedAt,
                               IngestionRun.Status status, IngestionCounts counts, int apiCalls,
                               Integer rateLimitRemaining, String errorMessage, String details) {
        return repository.save(IngestionRun.builder()
                .dataSource(dataSource)
                .feed(feed)
                .startedAt(startedAt)
                .finishedAt(finishedAt)
                .status(status)
                .recordsFetched(counts.fetched())
                .recordsInserted(counts.inserted())
                .recordsUpdated(counts.updated())
                .recordsUnchanged(counts.unchanged())
                .recordsSkipped(counts.skipped())
                .apiCalls(apiCalls)
                .rateLimitRemaining(rateLimitRemaining)
                .details(truncate(details, MAX_DETAILS_LENGTH))
                .errorMessage(truncate(errorMessage, MAX_ERROR_LENGTH))
                .build());
    }

    @Transactional(readOnly = true)
    public Optional<IngestionRun> latest(String dataSource, String feed) {
        return repository.findFirstByDataSourceAndFeedOrderByStartedAtDesc(dataSource, feed);
    }

    @Transactional(readOnly = true)
    public Optional<IngestionRun> latestSuccess(String dataSource, String feed) {
        return repository.findFirstByDataSourceAndFeedAndStatusOrderByStartedAtDesc(
                dataSource, feed, IngestionRun.Status.SUCCESS);
    }

    /** API calls recorded for a feed since {@code since}; survives restarts because it is read from the run table. */
    @Transactional(readOnly = true)
    public long apiCallsSince(String dataSource, String feed, Instant since) {
        return repository.sumApiCallsSince(dataSource, feed, since);
    }

    /**
     * Deletes run records older than {@code before}. Runs of sources with a monthly budget are kept back to the
     * start of that month (UTC), so the budget still counts every request made this month.
     */
    @Transactional
    public int prune(Instant before) {
        return repository.deleteOlderThan(before, MONTHLY_BUDGET_SOURCES, startOfMonthUtc(before));
    }

    static Instant startOfMonthUtc(Instant instant) {
        return instant.atZone(ZoneOffset.UTC).toLocalDate().withDayOfMonth(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
