package com.aerosync.network;

import com.aerosync.events.EventTypes;
import com.aerosync.model.Aircraft;
import com.aerosync.model.AppUser;
import com.aerosync.model.DependencyType;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.FlightDependency;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.model.UserRole;
import com.aerosync.propagation.DisruptionWorkflowService;
import com.aerosync.propagation.DisruptionWorkflowService.ReportCommand;
import com.aerosync.propagation.ProposalDecisionService;
import com.aerosync.repository.FlightDependencyRepository;
import com.aerosync.repository.FlightInstanceRepository;
import com.aerosync.repository.OperationalEventRepository;
import com.aerosync.repository.ResolutionProposalRepository;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An aircraft swap is applied in one database transaction: when a write fails
 * part-way (here: the dependency update after the flights were reassigned),
 * nothing of the swap remains, the proposal stays accepted, no "applied" event
 * is published, and the same approval can be applied once the failure is gone.
 *
 * <p>Like {@link SharedDisruptionIntegrationTest}, the workflow commits in its
 * own transactions, so this class commits its data and wipes it after each
 * test (own in-memory database).</p>
 */
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aerosync-swap-${random.uuid};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
                + "DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=MONTH,YEAR,DAY,HOUR,MINUTE,SECOND,VALUE,KEY,USER;"
                + "DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000;INIT=CREATE DOMAIN IF NOT EXISTS JSONB AS JSON",
        "aerosync.propagation.enabled=true",
        "aerosync.propagation.max-depth=2"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(AircraftSwapRollbackIntegrationTest.FailingDependencyWrites.class)
class AircraftSwapRollbackIntegrationTest extends OperationalNetworkTestSupport {

    /** When set, saving a dependency relabelled by a swap fails (simulated database error). */
    static final AtomicBoolean FAIL_RELABEL = new AtomicBoolean();

    /** Wraps the real repository; only the swap executor's relabel write can be made to fail. */
    @TestConfiguration
    static class FailingDependencyWrites {

        @Bean
        @Primary
        FlightDependencyRepository failingFlightDependencyRepository(
                @Qualifier("flightDependencyRepository") FlightDependencyRepository real) {
            return (FlightDependencyRepository) Proxy.newProxyInstance(
                    FlightDependencyRepository.class.getClassLoader(), new Class<?>[]{FlightDependencyRepository.class},
                    (proxy, method, args) -> {
                        if (FAIL_RELABEL.get() && method.getName().equals("save") && args != null && args.length == 1
                                && args[0] instanceof FlightDependency dependency && dependency.getMetadata() != null
                                && dependency.getMetadata().containsKey("reassigned_by_proposal")) {
                            throw new IllegalStateException("simulated database failure");
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Autowired
    DataSource dataSource;

    @Autowired
    DisruptionWorkflowService workflow;

    @Autowired
    ProposalDecisionService decisions;

    @Autowired
    ResolutionProposalRepository proposals;

    @Autowired
    FlightInstanceRepository flightInstances;

    @Autowired
    OperationalEventRepository events;

    FlightInstance ai101;
    FlightInstance ai102;
    FlightInstance ai201;
    AuthenticatedUser bomOps;

    @BeforeEach
    void setUp() {
        insertReferenceAirports();
        for (String registration : List.of("VT-R1A", "VT-R1B")) {
            Aircraft aircraft = aircraft(registration);
            aircraft.setCurrentAirport(airportRepository.findByIataCode("BOM").orElseThrow());
            aircraftRepository.save(aircraft);
        }
        ai101 = flight("AI101", "BOM", "BLR", DAY, 3, 0, 105, "VT-R1A");
        ai102 = flight("AI102", "BLR", "DEL", DAY, 5, 30, 165, "VT-R1A");
        ai201 = flight("AI201", "BOM", "CCU", DAY, 6, 30, 150, "VT-R1B");
        dependency(ai101, ai102, DependencyType.AIRCRAFT_ROTATION, 0.95, 35, Map.of("aircraft_registration", "VT-R1A"));
        AppUser user = user("swap.bom.ops", UserRole.OPERATIONS_CONTROLLER, true, "BOM");
        bomOps = new AuthenticatedUser(user.getUserId(), user.getUsername(), user.getDisplayName(), user.getRole(),
                AirportScope.of("BOM"));
    }

    @AfterEach
    void wipe() throws SQLException {
        FAIL_RELABEL.set(false);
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

    private String registration(FlightInstance flight) {
        return flightInstances.findGraphFlightById(flight.getFlightId()).orElseThrow().getAircraft().getRegistration();
    }

    private long executedEvents() {
        return events.findAll().stream().filter(e -> EventTypes.PROPOSAL_EXECUTED.equals(e.getEventType())).count();
    }

    @Test
    void aFailureWhileApplyingASwapLeavesNoPartialSwap() {
        long id = workflow.report(new ReportCommand(ai101.getFlightId(), DisruptionType.AIRCRAFT_FAULT, 120, null, null,
                "swap-rollback-it"), bomOps).disruption().getId();
        ResolutionProposal swap = proposals.findByDisruptionIdAndAirportCodeOrderByIdAsc(id, "BOM").stream()
                .filter(p -> p.getActionType() == ProposalActionType.AIRCRAFT_SWAP)
                .findFirst().orElseThrow(() -> new AssertionError("no swap proposed"));
        ResolutionProposal accepted = decisions.accept(swap.getId(), swap.getVersion(), null, bomOps);
        int delayBefore = flightInstances.findGraphFlightById(ai101.getFlightId()).orElseThrow().getDelayMinutes();

        FAIL_RELABEL.set(true);
        assertThrows(RuntimeException.class, () -> decisions.execute(swap.getId(), accepted.getVersion(), bomOps));
        FAIL_RELABEL.set(false);

        // The flights were reassigned before the failing write: all of it was rolled back.
        assertEquals("VT-R1A", registration(ai101));
        assertEquals("VT-R1A", registration(ai102));
        assertEquals("VT-R1B", registration(ai201));
        assertEquals(delayBefore, flightInstances.findGraphFlightById(ai101.getFlightId()).orElseThrow().getDelayMinutes());
        ResolutionProposal after = proposals.findById(swap.getId()).orElseThrow();
        assertEquals(ProposalStatus.ACCEPTED, after.getStatus());
        assertEquals(accepted.getVersion(), after.getVersion());
        assertEquals(0, executedEvents());

        // The same approval applies cleanly once the failure is gone, exactly once.
        decisions.execute(swap.getId(), after.getVersion(), bomOps);
        assertEquals("VT-R1B", registration(ai101));
        assertEquals("VT-R1B", registration(ai102));
        assertEquals("VT-R1A", registration(ai201));
        assertEquals(ProposalStatus.EXECUTED, proposals.findById(swap.getId()).orElseThrow().getStatus());
        assertEquals(1, executedEvents());
    }
}
