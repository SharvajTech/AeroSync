package com.aerosync.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the real Flyway migrations against a real PostgreSQL (the other tests
 * use H2 with a schema generated from the entities, so they do not execute
 * the migration SQL).
 *
 * <p>Enabled only when {@code AEROSYNC_TEST_POSTGRES_URL} is set, for example
 * in CI where a PostgreSQL service container is available:</p>
 * <pre>
 * AEROSYNC_TEST_POSTGRES_URL=jdbc:postgresql://localhost:5432/aerosync_test
 * AEROSYNC_TEST_POSTGRES_USER=postgres
 * AEROSYNC_TEST_POSTGRES_PASSWORD=...
 * </pre>
 * Each run works in its own schema and drops it afterwards.
 */
@EnabledIfEnvironmentVariable(named = "AEROSYNC_TEST_POSTGRES_URL", matches = ".+")
class FlywayMigrationPostgresTest {

    private static final String URL = System.getenv("AEROSYNC_TEST_POSTGRES_URL");
    private static final String USER = System.getenv().getOrDefault("AEROSYNC_TEST_POSTGRES_USER", "postgres");
    private static final String PASSWORD = System.getenv().getOrDefault("AEROSYNC_TEST_POSTGRES_PASSWORD", "");

    @Test
    void migrationsApplyToAnEmptySchemaValidateAndAreNotAppliedTwice() throws Exception {
        String schema = "aerosync_migration_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Flyway flyway = Flyway.configure()
                .dataSource(URL, USER, PASSWORD)
                .schemas(schema)
                .defaultSchema(schema)
                .locations("classpath:db/migration")
                .load();
        try {
            MigrateResult first = flyway.migrate();
            assertTrue(first.success);
            assertEquals(8, first.migrationsExecuted, "V1 to V8");
            assertEquals("8", first.targetSchemaVersion);

            flyway.validate();
            assertEquals(0, flyway.migrate().migrationsExecuted, "a second run must find nothing to do");

            try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
                 Statement statement = connection.createStatement()) {
                statement.execute("SET search_path TO " + schema);
                assertEquals(15, count(statement, "SELECT count(*) FROM airports WHERE icao_code IS NOT NULL"));
                assertEquals(0, count(statement, "SELECT count(*) FROM app_users"));
                // Stage 4 disruption types are accepted, unknown ones are not.
                statement.execute("INSERT INTO disruptions (flight_id, status, type, detection_key) "
                        + "VALUES ('AI-1', 'DETECTED', 'TURNAROUND_CONFLICT', 'k')");
                assertThrows(Exception.class, () -> statement.execute(
                        "INSERT INTO disruptions (flight_id, status, type) VALUES ('AI-1', 'DETECTED', 'BOGUS')"));
                // One open disruption per detected event.
                assertThrows(Exception.class, () -> statement.execute(
                        "INSERT INTO disruptions (flight_id, status, type, detection_key) "
                                + "VALUES ('AI-1', 'PROPOSED', 'TURNAROUND_CONFLICT', 'k')"));

                // Stage 5: shared disruptions, per-airport proposals and their audit trail.
                assertEquals(6, count(statement, "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema = current_schema() AND table_name IN ('disruption_airports', "
                        + "'disruption_propagations', 'resolution_proposals', 'proposal_decisions', "
                        + "'operational_events', 'operational_event_airports')"));
                statement.execute("INSERT INTO disruptions (flight_id, status, type, idempotency_key) "
                        + "VALUES ('AI-2', 'DETECTED', 'AIRCRAFT_FAULT', 'report-1')");
                // A retried report cannot create a second disruption; reports without a key are independent.
                assertThrows(Exception.class, () -> statement.execute(
                        "INSERT INTO disruptions (flight_id, status, type, idempotency_key) "
                                + "VALUES ('AI-5', 'DETECTED', 'AIRCRAFT_FAULT', 'report-1')"));
                statement.execute("INSERT INTO disruptions (flight_id, status, type) VALUES ('AI-3', 'DETECTED', 'AIRCRAFT_FAULT')");
                statement.execute("INSERT INTO disruptions (flight_id, status, type) VALUES ('AI-4', 'DETECTED', 'AIRCRAFT_FAULT')");
                assertThrows(Exception.class, () -> statement.execute("UPDATE disruptions SET propagation_max_depth = 9"));

                statement.execute("INSERT INTO resolution_proposals (disruption_id, airport_code, hop, revision, "
                        + "action_type, action_key, title, reason, affected_flight_ids, expected_impact, trade_offs, "
                        + "constraints_checked, upstream_decisions, planned_changes, executable, status, "
                        + "basis_fingerprint, created_at, updated_at) "
                        + "SELECT id, 'BOM', 0, 1, 'DELAY_ADJUSTMENT', 'RETIME:x:60', 't', 'r', '[]', '{}', '[]', "
                        + "'[]', '[]', '{}', TRUE, 'PENDING', 'fp', now(), now() FROM disruptions "
                        + "WHERE idempotency_key = 'report-1'");
                assertThrows(Exception.class, () -> statement.execute(
                        "UPDATE resolution_proposals SET status = 'APPROVED'"));
                // Executed needs an execution time: accepting alone never makes a proposal executed.
                assertThrows(Exception.class, () -> statement.execute(
                        "UPDATE resolution_proposals SET status = 'EXECUTED'"));
                // The same action for the same assumptions is stored once.
                assertThrows(Exception.class, () -> statement.execute("INSERT INTO resolution_proposals "
                        + "(disruption_id, airport_code, hop, revision, action_type, action_key, title, reason, "
                        + "affected_flight_ids, expected_impact, trade_offs, constraints_checked, upstream_decisions, "
                        + "planned_changes, executable, status, basis_fingerprint, created_at, updated_at) "
                        + "SELECT disruption_id, airport_code, hop, 2, action_type, action_key, title, reason, "
                        + "affected_flight_ids, expected_impact, trade_offs, constraints_checked, upstream_decisions, "
                        + "planned_changes, executable, status, basis_fingerprint, now(), now() FROM resolution_proposals"));
                assertThrows(Exception.class, () -> statement.execute("INSERT INTO proposal_decisions "
                        + "(proposal_id, disruption_id, airport_code, decision, actor, proposal_version, created_at) "
                        + "SELECT id, disruption_id, airport_code, 'APPROVED', 'x', 0, now() FROM resolution_proposals"));
                statement.execute("INSERT INTO proposal_decisions "
                        + "(proposal_id, disruption_id, airport_code, decision, actor, proposal_version, created_at) "
                        + "SELECT id, disruption_id, airport_code, 'REJECTED', 'x', 0, now() FROM resolution_proposals");
                assertEquals(1, count(statement, "SELECT count(*) FROM proposal_decisions"));

                // V6: external flight status, one row per provider, flight, date and departure airport.
                String status = "INSERT INTO external_flight_status (status_id, data_source, flight_iata, flight_date, "
                        + "departure_iata, first_retrieved_at, retrieved_at) VALUES (gen_random_uuid(), 'AVIATIONSTACK', "
                        + "'AI101', DATE '2026-11-18', 'BOM', now(), now())";
                statement.execute(status);
                assertThrows(Exception.class, () -> statement.execute(status));
                // V6: evaluation store; a prediction must be made before the scheduled departure.
                String evaluation = "INSERT INTO prediction_evaluations (evaluation_id, flight_iata, flight_date, "
                        + "departure_iata, arrival_iata, scheduled_departure, predicted_at, model_name, model_version, "
                        + "delay_probability, decision_threshold, predicted_delayed, features, feature_provenance, "
                        + "imputed_feature_count, schedule_source, schedule_retrieved_at, outcome_status, "
                        + "delay_threshold_minutes, created_by, created_at, updated_at) VALUES (gen_random_uuid(), "
                        + "'AI101', DATE '2026-11-18', 'BOM', 'DEL', TIMESTAMPTZ '2026-11-18 10:00:00+00', %s, "
                        + "'stacking_ensemble', '%s', %s, 0.5, TRUE, '{}', '{}', 4, 'AVIATIONSTACK', now(), '%s', 15, "
                        + "'x', now(), now())";
                statement.execute(String.format(evaluation, "TIMESTAMPTZ '2026-11-18 09:00:00+00'", "v1", "0.7",
                        "PENDING"));
                assertThrows(Exception.class, () -> statement.execute(String.format(evaluation,
                        "TIMESTAMPTZ '2026-11-18 10:30:00+00'", "v2", "0.7", "PENDING")), "after departure");
                assertThrows(Exception.class, () -> statement.execute(String.format(evaluation,
                        "TIMESTAMPTZ '2026-11-18 09:00:00+00'", "v1", "0.7", "PENDING")), "same flight and model");
                assertThrows(Exception.class, () -> statement.execute(String.format(evaluation,
                        "TIMESTAMPTZ '2026-11-18 09:00:00+00'", "v3", "1.4", "PENDING")), "not a probability");
                assertThrows(Exception.class, () -> statement.execute(String.format(evaluation,
                        "TIMESTAMPTZ '2026-11-18 09:00:00+00'", "v4", "0.7", "GUESSED")), "unknown outcome");
                // V7: time zone and per-input notes are optional columns.
                statement.execute("UPDATE prediction_evaluations SET departure_timezone = 'America/New_York', "
                        + "feature_notes = '{\"crew_duty_hours\": \"no real crew data\"}'");
                assertEquals(1, count(statement, "SELECT count(*) FROM prediction_evaluations "
                        + "WHERE feature_notes ->> 'crew_duty_hours' = 'no real crew data'"));
                // V8: one request counter per provider and month; never negative, never duplicated.
                statement.execute("INSERT INTO provider_request_counts VALUES "
                        + "('AVIATIONSTACK/2026-11-01', 'AVIATIONSTACK', DATE '2026-11-01', 0, now())");
                assertThrows(Exception.class, () -> statement.execute("INSERT INTO provider_request_counts VALUES "
                        + "('AVIATIONSTACK/2026-11-01', 'AVIATIONSTACK', DATE '2026-11-01', 0, now())"), "one row per month");
                assertThrows(Exception.class, () -> statement.execute(
                        "UPDATE provider_request_counts SET requests = -1"), "never negative");
            }
        } finally {
            try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void upgradingFromV6BackfillsTheDepartureTimeZoneAndLeavesTimestampsAlone() throws Exception {
        String schema = "aerosync_upgrade_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try {
            Flyway v6 = Flyway.configure().dataSource(URL, USER, PASSWORD).schemas(schema).defaultSchema(schema)
                    .locations("classpath:db/migration").target("6").load();
            assertEquals(6, v6.migrate().migrationsExecuted);
            try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
                 Statement statement = connection.createStatement()) {
                statement.execute("SET search_path TO " + schema);
                statement.execute("INSERT INTO external_flight_status (status_id, data_source, flight_iata, flight_date, "
                        + "departure_iata, departure_timezone, first_retrieved_at, retrieved_at) VALUES "
                        + "(gen_random_uuid(), 'AVIATIONSTACK', 'BA117', DATE '2026-11-18', 'LHR', 'Europe/London', "
                        + "now(), now())");
                String evaluation = "INSERT INTO prediction_evaluations (evaluation_id, flight_iata, flight_date, "
                        + "departure_iata, arrival_iata, scheduled_departure, predicted_at, model_name, model_version, "
                        + "delay_probability, decision_threshold, predicted_delayed, features, feature_provenance, "
                        + "imputed_feature_count, schedule_source, schedule_retrieved_at, outcome_status, "
                        + "delay_threshold_minutes, created_by, created_at, updated_at) VALUES (gen_random_uuid(), "
                        + "'%s', DATE '2026-11-18', '%s', 'JFK', TIMESTAMPTZ '2026-11-18 08:20:00+00', "
                        + "TIMESTAMPTZ '2026-11-18 06:00:00+00', 'stacking_ensemble', 'v1', 0.4, 0.5, FALSE, '{}', "
                        + "'{}', 4, 'AVIATIONSTACK', now(), 'PENDING', 15, 'x', now(), now())";
                statement.execute(String.format(evaluation, "BA117", "LHR"));
                statement.execute(String.format(evaluation, "AA100", "JFK"));   // no stored status: stays unknown
            }

            Flyway latest = Flyway.configure().dataSource(URL, USER, PASSWORD).schemas(schema).defaultSchema(schema)
                    .locations("classpath:db/migration").load();
            assertEquals(2, latest.migrate().migrationsExecuted, "V7 and V8");

            try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
                 Statement statement = connection.createStatement()) {
                statement.execute("SET search_path TO " + schema);
                assertEquals(1, count(statement, "SELECT count(*) FROM prediction_evaluations "
                        + "WHERE flight_iata = 'BA117' AND departure_timezone = 'Europe/London'"));
                assertEquals(1, count(statement, "SELECT count(*) FROM prediction_evaluations "
                        + "WHERE flight_iata = 'AA100' AND departure_timezone IS NULL"));
                assertEquals(2, count(statement, "SELECT count(*) FROM prediction_evaluations "
                        + "WHERE scheduled_departure = TIMESTAMPTZ '2026-11-18 08:20:00+00' "
                        + "AND predicted_at = TIMESTAMPTZ '2026-11-18 06:00:00+00' AND feature_notes IS NULL"),
                        "stored UTC instants unchanged");
            }
        } finally {
            try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    private static int count(Statement statement, String sql) throws Exception {
        try (ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }
}
