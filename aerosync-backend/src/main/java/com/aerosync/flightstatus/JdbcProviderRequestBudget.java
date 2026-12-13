package com.aerosync.flightstatus;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.LongSupplier;

/**
 * {@link ProviderRequestBudget} on {@code provider_request_counts}. Each statement runs and commits in its own
 * transaction, independent of the caller's. The reservation is a single conditional UPDATE, which the database
 * serializes per row, so concurrent requests from any number of backend instances never exceed the budget.
 */
@Component
public class JdbcProviderRequestBudget implements ProviderRequestBudget {

    static final String INSERT_SQL = "INSERT INTO provider_request_counts "
            + "(counter_key, data_source, period_start, requests, updated_at) VALUES (?, ?, ?, ?, ?)";
    static final String RESERVE_SQL = "UPDATE provider_request_counts SET requests = requests + 1, updated_at = ? "
            + "WHERE counter_key = ? AND requests < ?";
    static final String SELECT_SQL = "SELECT requests FROM provider_request_counts WHERE counter_key = ?";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate ownTransaction;
    private final Clock clock;

    public JdbcProviderRequestBudget(JdbcTemplate jdbc, PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.ownTransaction = new TransactionTemplate(transactions);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
    }

    @Override
    public boolean tryReserve(String dataSource, LocalDate periodStart, int budget, LongSupplier usedBeforeCounter) {
        String key = key(dataSource, periodStart);
        if (used(dataSource, periodStart).isEmpty()) {
            int seed = (int) Math.min(Integer.MAX_VALUE, Math.max(0, usedBeforeCounter.getAsLong()));
            try {
                ownTransaction.executeWithoutResult(status ->
                        jdbc.update(INSERT_SQL, key, dataSource, periodStart, seed, Timestamp.from(clock.instant())));
            } catch (DataIntegrityViolationException createdConcurrently) {
                // Another request or instance created the row first; reserve against it below.
            }
        }
        Integer updated = ownTransaction.execute(status ->
                jdbc.update(RESERVE_SQL, Timestamp.from(clock.instant()), key, budget));
        return updated != null && updated == 1;
    }

    @Override
    public OptionalLong used(String dataSource, LocalDate periodStart) {
        List<Long> rows = jdbc.query(SELECT_SQL, (rs, i) -> rs.getLong(1), key(dataSource, periodStart));
        return rows.isEmpty() ? OptionalLong.empty() : OptionalLong.of(rows.get(0));
    }

    static String key(String dataSource, LocalDate periodStart) {
        return dataSource + "/" + periodStart;
    }
}
