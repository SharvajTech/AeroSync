package com.aerosync.flightstatus;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The request counter on a real PostgreSQL (V8): reservations from two independent connection pools (two backend
 * instances) racing for the same month never exceed the budget. Runs only with {@code AEROSYNC_TEST_POSTGRES_URL}.
 */
@EnabledIfEnvironmentVariable(named = "AEROSYNC_TEST_POSTGRES_URL", matches = ".+")
class ProviderRequestBudgetPostgresTest {

    private static final String URL = System.getenv("AEROSYNC_TEST_POSTGRES_URL");
    private static final String USER = System.getenv().getOrDefault("AEROSYNC_TEST_POSTGRES_USER", "postgres");
    private static final String PASSWORD = System.getenv().getOrDefault("AEROSYNC_TEST_POSTGRES_PASSWORD", "");
    private static final LocalDate NOVEMBER = LocalDate.parse("2026-11-01");

    private String schema;

    @BeforeEach
    void migrate() {
        schema = "aerosync_budget_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Flyway.configure().dataSource(URL, USER, PASSWORD).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration").load().migrate();
    }

    @AfterEach
    void drop() {
        new JdbcTemplate(dataSource()).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    private DriverManagerDataSource dataSource() {
        DriverManagerDataSource source = new DriverManagerDataSource(URL, USER, PASSWORD);
        source.setSchema(schema);
        return source;
    }

    /** A backend instance: its own data source and transaction manager. */
    private JdbcProviderRequestBudget instance() {
        DriverManagerDataSource source = dataSource();
        return new JdbcProviderRequestBudget(new JdbcTemplate(source), new DataSourceTransactionManager(source),
                Clock.systemUTC());
    }

    @Test
    void concurrentReservationsFromTwoInstancesNeverExceedTheBudget() throws Exception {
        List<JdbcProviderRequestBudget> instances = List.of(instance(), instance());
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            JdbcProviderRequestBudget budget = instances.get(i % 2);
            results.add(pool.submit(() -> {
                start.await();
                return budget.tryReserve("AVIATIONSTACK", NOVEMBER, 7, () -> 0);
            }));
        }
        start.countDown();
        int granted = 0;
        for (Future<Boolean> result : results) {
            if (result.get(30, TimeUnit.SECONDS)) {
                granted++;
            }
        }
        pool.shutdown();

        assertEquals(7, granted, "exactly the budget is granted, whichever instance asks");
        assertEquals(7L, instances.get(0).used("AVIATIONSTACK", NOVEMBER).orElseThrow());
        assertTrue(instances.get(1).used("AVIATIONSTACK", LocalDate.parse("2026-12-01")).isEmpty(),
                "each month has its own counter");
    }

    @Test
    void aNewCounterStartsFromTheRequestsAlreadyRecordedThisMonth() {
        JdbcProviderRequestBudget budget = instance();
        assertTrue(budget.tryReserve("AVIATIONSTACK", NOVEMBER, 3, () -> 2));
        assertEquals(3L, budget.used("AVIATIONSTACK", NOVEMBER).orElseThrow());
        assertEquals(false, budget.tryReserve("AVIATIONSTACK", NOVEMBER, 3, () -> 0));
        assertEquals(3L, budget.used("AVIATIONSTACK", NOVEMBER).orElseThrow(), "a refused request is not counted");
    }
}
