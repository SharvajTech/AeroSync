package com.aerosync.propagation;

import com.aerosync.datasource.DataSourceMode;
import com.aerosync.datasource.DataSourcePolicy;
import com.aerosync.events.EventPublisher;
import com.aerosync.model.Aircraft;
import com.aerosync.model.AircraftStatus;
import com.aerosync.model.Airport;
import com.aerosync.model.DataOrigin;
import com.aerosync.model.DependencyType;
import com.aerosync.model.Disruption;
import com.aerosync.model.DisruptionAirport;
import com.aerosync.model.DisruptionPropagation;
import com.aerosync.model.Flight;
import com.aerosync.model.FlightDependency;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.FlightInstanceStatus;
import com.aerosync.model.FlightSchedule;
import com.aerosync.model.OperationalEvent;
import com.aerosync.model.ProposalDecision;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.model.UserRole;
import com.aerosync.repository.AirportRepository;
import com.aerosync.repository.DisruptionAirportRepository;
import com.aerosync.repository.DisruptionPropagationRepository;
import com.aerosync.repository.DisruptionRepository;
import com.aerosync.repository.FlightDependencyRepository;
import com.aerosync.repository.FlightInstanceRepository;
import com.aerosync.repository.FlightRepository;
import com.aerosync.repository.OperationalEventRepository;
import com.aerosync.repository.ProposalDecisionRepository;
import com.aerosync.repository.ResolutionProposalRepository;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import com.aerosync.service.DisruptionService;
import com.aerosync.testsupport.InMemoryRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * TEST ONLY. An operational network and the Stage 5 services wired on
 * in-memory repositories (no database, no Spring context, no external API).
 *
 * <p>The disruption row lock ({@code findByIdForUpdate}) is simulated with a
 * lock per disruption that is held until the surrounding
 * {@link TransactionRunner#inNewTransaction} returns, as a database row lock
 * is held until commit. The real repositories and SQL are covered by the
 * Spring integration tests and {@code FlywayMigrationPostgresTest}.</p>
 *
 * <p>Default network on 2026-11-12 (UTC times), all A320 unless stated:</p>
 * <pre>
 *   AI101 BOM-BLR 03:00-04:45  VT-AAA   (the flight disrupted in most tests)
 *   AI102 BLR-DEL 05:30-08:15  VT-AAA   rotation from AI101 (min 35, slack 10)
 *   AI103 DEL-HYD 09:00-11:00  VT-AAA   rotation from AI102 (min 35, slack 10)
 *   AI104 HYD-MAA 12:00-13:15  VT-AAA   rotation from AI103: hop 3, never propagated
 *   AI201 BOM-CCU 06:30-09:00  VT-XXX   later BOM departure of an aircraft on the ground at BOM
 *   AI301 BLR-HYD 05:20-06:40  VT-CCC   passenger connection from AI101 (MCT 30, 42 passengers)
 * </pre>
 */
final class NetworkFixture {

    static final LocalDate DAY = LocalDate.of(2026, 11, 12);

    final Map<String, Airport> airportsByCode = new LinkedHashMap<>();
    final Map<String, Aircraft> aircraftByReg = new LinkedHashMap<>();
    final Map<String, FlightInstance> flightsByNumber = new LinkedHashMap<>();

    final InMemoryRepository<FlightInstance, UUID> flights;
    final InMemoryRepository<FlightDependency, UUID> dependencies;
    final InMemoryRepository<Disruption, Long> disruptionRows;
    final InMemoryRepository<DisruptionAirport, Long> airportRows;
    final InMemoryRepository<DisruptionPropagation, Long> propagationRows;
    final InMemoryRepository<ResolutionProposal, Long> proposalRows;
    final InMemoryRepository<ProposalDecision, Long> decisionRows;
    final InMemoryRepository<OperationalEvent, Long> eventRows;
    final InMemoryRepository<Airport, UUID> airportEntities;

    final LockingTransactions transactions = new LockingTransactions();
    final AtomicInteger wakeups = new AtomicInteger();
    final Clock clock = Clock.fixed(Instant.parse("2026-11-12T02:00:00Z"), ZoneOffset.UTC);

    final FlightInstanceRepository flightRepository;
    final FlightDependencyRepository dependencyRepository;
    final DisruptionRepository disruptionRepository;
    final DisruptionAirportRepository disruptionAirportRepository;
    final DisruptionPropagationRepository propagationRepository;
    final ResolutionProposalRepository proposalRepository;
    final ProposalDecisionRepository decisionRepository;
    final OperationalEventRepository eventRepository;

    PropagationSettings settings = PropagationSettings.defaults();
    ProposalEngine.SwapCandidateFinder swapFinder;
    EventPublisher events;
    DisruptionService disruptionService;
    DisruptionWorkflowService workflow;
    ProposalDecisionService decisions;
    DisruptionQueryService queries;
    ProposalExecutor executor;
    JpaNetworkData network;

    NetworkFixture() {
        AtomicLong ids = new AtomicLong();
        flights = InMemoryRepository.<FlightInstance, UUID>of(FlightInstance::getFlightId, f -> f.setVersion(0L))
                .onUpdate(f -> f.setVersion((f.getVersion() == null ? 0L : f.getVersion()) + 1));
        dependencies = InMemoryRepository.<FlightDependency, UUID>of(FlightDependency::getDependencyId, d -> {
            d.setDependencyId(UUID.randomUUID());
            if (d.getActive() == null) {
                d.setActive(true);
            }
        });
        disruptionRows = InMemoryRepository.of(Disruption::getId, d -> {
            if (d.getIdempotencyKey() != null && disruptionRowsList().stream()
                    .anyMatch(o -> d.getIdempotencyKey().equals(o.getIdempotencyKey()))) {
                throw new DataIntegrityViolationException("uk_disruptions_idempotency_key");
            }
            if (d.getDetectionKey() != null && disruptionRowsList().stream()
                    .anyMatch(o -> d.getDetectionKey().equals(o.getDetectionKey())
                            && Disruption.OPEN_STATUSES.contains(o.getStatus()))) {
                throw new DataIntegrityViolationException("uk_disruptions_open_detection");
            }
            d.setId(ids.incrementAndGet());
        });
        airportRows = InMemoryRepository.of(DisruptionAirport::getId, a -> {
            if (airportRowsList().stream().anyMatch(o -> o.getDisruptionId().equals(a.getDisruptionId())
                    && o.getAirportCode().equals(a.getAirportCode()))) {
                throw new DataIntegrityViolationException("uk_disruption_airports");
            }
            a.setId(ids.incrementAndGet());
        });
        propagationRows = InMemoryRepository.of(DisruptionPropagation::getId, p -> {
            if (propagationRowsList().stream().anyMatch(o -> o.getDisruptionId().equals(p.getDisruptionId())
                    && o.getFlightId().equals(p.getFlightId()))) {
                throw new DataIntegrityViolationException("uk_disruption_propagations");
            }
            p.setId(ids.incrementAndGet());
        });
        proposalRows = InMemoryRepository.<ResolutionProposal, Long>of(ResolutionProposal::getId, p -> {
            if (proposalRowsList().stream().anyMatch(o -> o.getDisruptionId().equals(p.getDisruptionId())
                    && o.getAirportCode().equals(p.getAirportCode())
                    && o.getBasisFingerprint().equals(p.getBasisFingerprint())
                    && o.getActionKey().equals(p.getActionKey()))) {
                throw new DataIntegrityViolationException("uk_resolution_proposals_action");
            }
            p.setId(ids.incrementAndGet());
            p.setVersion(0L);
        }).onUpdate(p -> p.setVersion(p.getVersion() + 1));
        decisionRows = InMemoryRepository.of(ProposalDecision::getId, d -> d.setId(ids.incrementAndGet()));
        AtomicLong eventIds = new AtomicLong();
        eventRows = InMemoryRepository.of(OperationalEvent::getId, e -> e.setId(eventIds.incrementAndGet()));
        airportEntities = InMemoryRepository.of(Airport::getAirportId, a -> a.setAirportId(UUID.randomUUID()));

        flights.query("findGraphFlightById", (rows, a) -> rows.stream()
                        .filter(f -> f.getFlightId().equals(a[0])).findFirst())
                .query("findGraphFlightsByIds", (rows, a) -> rows.stream()
                        .filter(f -> ((Collection<?>) a[0]).contains(f.getFlightId())).toList())
                .query("findDeparturesInWindow", (rows, a) -> rows.stream()
                        .filter(f -> f.getSchedule().getOrigin().getIataCode().equals(a[0])
                                && !f.getSchedule().getScheduledDeparture().isBefore((Instant) a[1])
                                && f.getSchedule().getScheduledDeparture().isBefore((Instant) a[2])).toList())
                .query("findByAircraftInWindow", (rows, a) -> rows.stream()
                        .filter(f -> f.getAircraft() != null
                                && ((Collection<?>) a[0]).contains(f.getAircraft().getAircraftId())
                                && !f.getSchedule().getScheduledDeparture().isBefore((Instant) a[1])
                                && f.getSchedule().getScheduledDeparture().isBefore((Instant) a[2])).toList())
                .query("findByAircraftFrom", (rows, a) -> rows.stream()
                        .filter(f -> f.getAircraft() != null
                                && ((Collection<?>) a[0]).contains(f.getAircraft().getAircraftId())
                                && !f.getSchedule().getScheduledDeparture().isBefore((Instant) a[1])).toList());
        dependencies.query("findActiveOutgoing", (rows, a) -> rows.stream()
                        .filter(d -> d.getActive() && ((Collection<?>) a[0]).contains(d.getSourceFlight().getFlightId()))
                        .toList())
                .query("findActiveIncoming", (rows, a) -> rows.stream()
                        .filter(d -> d.getActive() && ((Collection<?>) a[0]).contains(d.getTargetFlight().getFlightId()))
                        .toList())
                .query("findActiveTouching", (rows, a) -> rows.stream()
                        .filter(d -> d.getActive() && (((Collection<?>) a[0]).contains(d.getSourceFlight().getFlightId())
                                || ((Collection<?>) a[0]).contains(d.getTargetFlight().getFlightId()))).toList())
                .query("findBySourceFlight_FlightIdAndTargetFlight_FlightIdAndDependencyType", (rows, a) -> rows.stream()
                        .filter(d -> d.getSourceFlight().getFlightId().equals(a[0])
                                && d.getTargetFlight().getFlightId().equals(a[1]) && d.getDependencyType() == a[2])
                        .findFirst());
        disruptionRows.query("findByIdForUpdate", (rows, a) -> rows.stream()
                        .filter(d -> d.getId().equals(a[0])).findFirst())
                .query("findByIdempotencyKey", (rows, a) -> rows.stream()
                        .filter(d -> a[0].equals(d.getIdempotencyKey())).findFirst())
                .query("findByFlightInstanceIdAndTypeAndStatusIn", (rows, a) -> rows.stream()
                        .filter(d -> a[0].equals(d.getFlightInstanceId()) && d.getType() == a[1]
                                && ((Collection<?>) a[2]).contains(d.getStatus())).toList())
                .query("findByStatus", (rows, a) -> rows.stream().filter(d -> d.getStatus() == a[0]).toList())
                .query("findByStatusIn", (rows, a) -> rows.stream()
                        .filter(d -> ((Collection<?>) a[0]).contains(d.getStatus())).toList())
                .query("findByIdIn", (rows, a) -> rows.stream()
                        .filter(d -> ((Collection<?>) a[0]).contains(d.getId())).toList());
        airportRows.query("findByDisruptionIdOrderByHopAscAirportCodeAsc", (rows, a) -> rows.stream()
                        .filter(r -> r.getDisruptionId().equals(a[0]))
                        .sorted(Comparator.comparing(DisruptionAirport::getHop).thenComparing(DisruptionAirport::getAirportCode))
                        .toList())
                .query("findByDisruptionIdAndAirportCode", (rows, a) -> rows.stream()
                        .filter(r -> r.getDisruptionId().equals(a[0]) && r.getAirportCode().equals(a[1])).findFirst())
                .query("findByDisruptionIdIn", (rows, a) -> rows.stream()
                        .filter(r -> ((Collection<?>) a[0]).contains(r.getDisruptionId())).toList())
                .query("findDisruptionIdsByAirportCodeIn", (rows, a) -> rows.stream()
                        .filter(r -> ((Collection<?>) a[0]).contains(r.getAirportCode()))
                        .map(DisruptionAirport::getDisruptionId).distinct().toList());
        propagationRows.query("findByDisruptionIdOrderByHopAscIdAsc", (rows, a) -> rows.stream()
                        .filter(r -> r.getDisruptionId().equals(a[0]))
                        .sorted(Comparator.comparing(DisruptionPropagation::getHop).thenComparing(DisruptionPropagation::getId))
                        .toList())
                .query("findByDisruptionIdAndFlightId", (rows, a) -> rows.stream()
                        .filter(r -> r.getDisruptionId().equals(a[0]) && r.getFlightId().equals(a[1])).findFirst())
                .query("findCoveredFlightIds", (rows, a) -> rows.stream()
                        .filter(r -> ((Collection<?>) a[0]).contains(r.getFlightId())
                                && disruptionRowsList().stream().anyMatch(d -> d.getId().equals(r.getDisruptionId())
                                && ((Collection<?>) a[1]).contains(d.getStatus())))
                        .map(DisruptionPropagation::getFlightId).distinct().toList());
        proposalRows.query("findByDisruptionIdOrderByIdAsc", (rows, a) -> rows.stream()
                        .filter(p -> p.getDisruptionId().equals(a[0]))
                        .sorted(Comparator.comparing(ResolutionProposal::getId)).toList())
                .query("findByDisruptionIdAndAirportCodeOrderByIdAsc", (rows, a) -> rows.stream()
                        .filter(p -> p.getDisruptionId().equals(a[0]) && p.getAirportCode().equals(a[1]))
                        .sorted(Comparator.comparing(ResolutionProposal::getId)).toList())
                .query("findByDisruptionIdInAndStatusIn", (rows, a) -> rows.stream()
                        .filter(p -> ((Collection<?>) a[0]).contains(p.getDisruptionId())
                                && ((Collection<?>) a[1]).contains(p.getStatus())).toList())
                .query("findByAirportCodeInAndStatusIn", (rows, a) -> rows.stream()
                        .filter(p -> ((Collection<?>) a[0]).contains(p.getAirportCode())
                                && ((Collection<?>) a[1]).contains(p.getStatus())).toList())
                .query("findDisruptionIdById", (rows, a) -> rows.stream()
                        .filter(p -> p.getId().equals(a[0])).map(ResolutionProposal::getDisruptionId).findFirst());
        decisionRows.query("findByDisruptionIdOrderByIdAsc", (rows, a) -> rows.stream()
                        .filter(d -> d.getDisruptionId().equals(a[0]))
                        .sorted(Comparator.comparing(ProposalDecision::getId)).toList())
                .query("findByProposalIdOrderByIdAsc", (rows, a) -> rows.stream()
                        .filter(d -> d.getProposalId().equals(a[0]))
                        .sorted(Comparator.comparing(ProposalDecision::getId)).toList());
        eventRows.query("findTop500ByIdGreaterThanOrderByIdAsc", (rows, a) -> rows.stream()
                        .filter(e -> e.getId() > (Long) a[0]).sorted(Comparator.comparing(OperationalEvent::getId))
                        .limit(500).toList())
                .query("findMaxId", (rows, a) -> rows.stream().mapToLong(OperationalEvent::getId).max().orElse(0L))
                .query("findVisible", (rows, a) -> page(rows.stream()
                        .filter(e -> e.getAudience().stream().anyMatch(((Collection<?>) a[0])::contains)).toList(),
                        (Pageable) a[1]))
                .query("findVisibleForDisruption", (rows, a) -> page(rows.stream()
                        .filter(e -> a[0].equals(e.getDisruptionId())
                                && e.getAudience().stream().anyMatch(((Collection<?>) a[1])::contains)).toList(),
                        (Pageable) a[2]));

        flightRepository = flights.as(FlightInstanceRepository.class);
        dependencyRepository = dependencies.as(FlightDependencyRepository.class);
        disruptionRepository = locking(disruptionRows.as(DisruptionRepository.class));
        disruptionAirportRepository = airportRows.as(DisruptionAirportRepository.class);
        propagationRepository = propagationRows.as(DisruptionPropagationRepository.class);
        proposalRepository = proposalRows.as(ResolutionProposalRepository.class);
        decisionRepository = decisionRows.as(ProposalDecisionRepository.class);
        eventRepository = eventRows.as(OperationalEventRepository.class);

        for (String code : List.of("BOM", "BLR", "DEL", "HYD", "MAA", "CCU")) {
            Airport airport = Airport.builder().airportId(UUID.randomUUID()).iataCode(code).airportName(code).build();
            airportsByCode.put(code, airport);
            airportEntities.as(AirportRepository.class).save(airport);
        }
        aircraft("VT-AAA", "A320", "BOM");
        aircraft("VT-XXX", "A320", "BOM");
        aircraft("VT-CCC", "A320", "BLR");
        swapFinder = new JpaSwapCandidateFinder(flightRepository);
        wire();
    }

    /** The default chain BOM→BLR→DEL→HYD→MAA, a swap partner at BOM and a connection at BLR. */
    NetworkFixture withDefaultNetwork() {
        FlightInstance ai101 = flight("AI101", "BOM", "BLR", "03:00", "04:45", "VT-AAA");
        FlightInstance ai102 = flight("AI102", "BLR", "DEL", "05:30", "08:15", "VT-AAA");
        FlightInstance ai103 = flight("AI103", "DEL", "HYD", "09:00", "11:00", "VT-AAA");
        FlightInstance ai104 = flight("AI104", "HYD", "MAA", "12:00", "13:15", "VT-AAA");
        flight("AI201", "BOM", "CCU", "06:30", "09:00", "VT-XXX");
        FlightInstance ai301 = flight("AI301", "BLR", "HYD", "05:20", "06:40", "VT-CCC");
        rotation(ai101, ai102, 35);
        rotation(ai102, ai103, 35);
        rotation(ai103, ai104, 35);
        connection(ai101, ai301, 30, 42);
        return this;
    }

    /** (Re)creates the services, e.g. after changing {@link #settings} or {@link #swapFinder}. */
    NetworkFixture wire() {
        network = new JpaNetworkData(flightRepository, dependencyRepository);
        events = new EventPublisher(eventRepository, transactions, wakeups::incrementAndGet, clock);
        DataSourcePolicy policy = new DataSourcePolicy(DataSourceMode.HYBRID);
        disruptionService = new DisruptionService(disruptionRepository,
                InMemoryRepository.<Flight, Long>of(Flight::getId, f -> { }).as(FlightRepository.class), policy,
                disruptionAirportRepository);
        workflow = new DisruptionWorkflowService(disruptionRepository, disruptionAirportRepository,
                propagationRepository, proposalRepository, decisionRepository, flightRepository, network, swapFinder,
                settings, events, transactions, policy, clock);
        executor = new ProposalExecutor(flightRepository, dependencyRepository);
        decisions = new ProposalDecisionService(workflow, proposalRepository, disruptionAirportRepository, executor,
                events, transactions, clock);
        queries = new DisruptionQueryService(disruptionRepository, disruptionAirportRepository, propagationRepository,
                proposalRepository, decisionRepository, eventRepository, dependencyRepository,
                airportEntities.as(AirportRepository.class), disruptionService, network);
        return this;
    }

    // ── Network building ────────────────────────────────────────────────────

    Aircraft aircraft(String registration, String type, String at) {
        Aircraft aircraft = Aircraft.builder().aircraftId(UUID.randomUUID()).registration(registration)
                .aircraftType(type).operatingAirline("AI").currentAirport(airportsByCode.get(at))
                .status(AircraftStatus.ACTIVE).dataOrigin(DataOrigin.SYNTHETIC).build();
        aircraftByReg.put(registration, aircraft);
        return aircraft;
    }

    FlightInstance flight(String number, String origin, String destination, String departure, String arrival,
                          String registration) {
        Instant dep = Instant.parse(DAY + "T" + departure + ":00Z");
        Instant arr = Instant.parse(DAY + "T" + arrival + ":00Z");
        FlightSchedule schedule = FlightSchedule.builder().scheduleId(UUID.randomUUID()).flightNumber(number)
                .origin(airportsByCode.get(origin)).destination(airportsByCode.get(destination))
                .scheduledDeparture(dep).scheduledArrival(arr).operatingAirline(number.substring(0, 2))
                .aircraftType(registration == null ? "A320" : aircraftByReg.get(registration).getAircraftType())
                .serviceDate(DAY).dataOrigin(DataOrigin.SYNTHETIC).build();
        FlightInstance instance = FlightInstance.builder().flightId(UUID.randomUUID()).schedule(schedule)
                .aircraft(registration == null ? null : aircraftByReg.get(registration)).delayMinutes(0)
                .status(FlightInstanceStatus.SCHEDULED).build();
        flights.as(FlightInstanceRepository.class).save(instance);
        instance.setVersion(0L);
        flightsByNumber.put(number, instance);
        return instance;
    }

    FlightDependency rotation(FlightInstance source, FlightInstance target, int minimumTurnaround) {
        return dependency(source, target, DependencyType.AIRCRAFT_ROTATION, 1.0, minimumTurnaround,
                Map.of("aircraft_registration", source.getAircraft() == null ? "?" : source.getAircraft().getRegistration()));
    }

    FlightDependency connection(FlightInstance source, FlightInstance target, int mct, int passengers) {
        return dependency(source, target, DependencyType.PASSENGER_CONNECTION, 0.6, mct,
                Map.of("connecting_passengers", passengers));
    }

    FlightDependency crew(FlightInstance source, FlightInstance target, int minimum) {
        return dependency(source, target, DependencyType.CREW_ROTATION, 0.9, minimum, Map.of("crew_pairing", "CP-1"));
    }

    FlightDependency constraint(FlightInstance source, FlightInstance target, double weight) {
        return dependency(source, target, DependencyType.OPERATIONAL_CONSTRAINT, weight, null, Map.of());
    }

    FlightDependency dependency(FlightInstance source, FlightInstance target, DependencyType type, double weight,
                                Integer minimum, Map<String, Object> metadata) {
        return dependencyRepository.save(FlightDependency.builder().sourceFlight(source).targetFlight(target)
                .dependencyType(type).impactWeight(weight).minimumConnectionMinutes(minimum)
                .metadata(new LinkedHashMap<>(metadata)).active(true).dataOrigin(DataOrigin.SYNTHETIC).build());
    }

    FlightInstance f(String number) {
        return Objects.requireNonNull(flightsByNumber.get(number), number);
    }

    UUID id(String number) {
        return f(number).getFlightId();
    }

    NetworkFlight snapshot(String number) {
        return NetworkFlight.of(f(number));
    }

    // ── Users ───────────────────────────────────────────────────────────────

    static AuthenticatedUser controller(String username, String... airports) {
        return new AuthenticatedUser(UUID.randomUUID(), username, username, UserRole.OPERATIONS_CONTROLLER,
                AirportScope.of(airports));
    }

    static AuthenticatedUser viewer(String username, String... airports) {
        return new AuthenticatedUser(UUID.randomUUID(), username, username, UserRole.OPERATIONS_VIEWER,
                AirportScope.of(airports));
    }

    static final AuthenticatedUser BOM_OPS = controller("bom.ops", "BOM");
    static final AuthenticatedUser BLR_OPS = controller("blr.ops", "BLR");
    static final AuthenticatedUser DEL_OPS = controller("del.ops", "DEL");
    static final AuthenticatedUser HYD_OPS = controller("hyd.ops", "HYD");
    static final AuthenticatedUser CCU_OPS = controller("ccu.ops", "CCU");
    static final AuthenticatedUser BOM_VIEWER = viewer("bom.viewer", "BOM");

    // ── Reading state ───────────────────────────────────────────────────────

    List<Disruption> disruptions() {
        return disruptionRowsList();
    }

    Disruption disruption(long id) {
        return disruptionRows.rows().stream().filter(d -> d.getId() == id).findFirst().orElseThrow();
    }

    List<DisruptionPropagation> propagations(long disruptionId) {
        return propagationRepository.findByDisruptionIdOrderByHopAscIdAsc(disruptionId);
    }

    List<DisruptionAirport> airports(long disruptionId) {
        return disruptionAirportRepository.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId);
    }

    List<ResolutionProposal> proposals(long disruptionId, String airport) {
        return proposalRepository.findByDisruptionIdAndAirportCodeOrderByIdAsc(disruptionId, airport);
    }

    List<ResolutionProposal> proposals(long disruptionId, String airport, com.aerosync.model.ProposalStatus status) {
        return proposals(disruptionId, airport).stream().filter(p -> p.getStatus() == status).toList();
    }

    List<OperationalEvent> events() {
        return eventRows.rows();
    }

    List<OperationalEvent> events(String type) {
        return eventRows.rows().stream().filter(e -> e.getEventType().equals(type)).toList();
    }

    private List<Disruption> disruptionRowsList() {
        return disruptionRows == null ? List.of() : disruptionRows.rows();
    }

    private List<DisruptionAirport> airportRowsList() {
        return airportRows == null ? List.of() : airportRows.rows();
    }

    private List<DisruptionPropagation> propagationRowsList() {
        return propagationRows == null ? List.of() : propagationRows.rows();
    }

    private List<ResolutionProposal> proposalRowsList() {
        return proposalRows == null ? List.of() : proposalRows.rows();
    }

    private static <T> PageImpl<T> page(List<T> all, Pageable pageable) {
        List<T> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparing((T e) -> ((OperationalEvent) e).getId()).reversed());
        int from = Math.min(sorted.size(), pageable.getPageNumber() * pageable.getPageSize());
        int to = Math.min(sorted.size(), from + pageable.getPageSize());
        return new PageImpl<>(sorted.subList(from, to), pageable, sorted.size());
    }

    // ── Simulated row lock ──────────────────────────────────────────────────

    /** Wraps the repository so findByIdForUpdate takes the disruption's lock (outside the store's monitor). */
    private DisruptionRepository locking(DisruptionRepository delegate) {
        return (DisruptionRepository) Proxy.newProxyInstance(DisruptionRepository.class.getClassLoader(),
                new Class<?>[]{DisruptionRepository.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findByIdForUpdate")) {
                        transactions.lock((Long) args[0]);
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** Transactions that hold the disruption locks taken inside them until they return. */
    static final class LockingTransactions implements TransactionRunner {

        private final Map<Long, ReentrantLock> locks = new ConcurrentHashMap<>();
        private final ThreadLocal<Deque<Frame>> frames = ThreadLocal.withInitial(ArrayDeque::new);
        final AtomicInteger transactionsRun = new AtomicInteger();

        private static final class Frame {
            final List<ReentrantLock> held = new ArrayList<>();
            final List<Runnable> afterCommit = new ArrayList<>();
        }

        void lock(long disruptionId) {
            ReentrantLock lock = locks.computeIfAbsent(disruptionId, k -> new ReentrantLock());
            Deque<Frame> stack = frames.get();
            if (stack.isEmpty()) {
                throw new IllegalStateException("findByIdForUpdate outside a transaction");
            }
            lock.lock();
            stack.peek().held.add(lock);
        }

        @Override
        public <T> T inNewTransaction(Supplier<T> work) {
            Frame frame = new Frame();
            frames.get().push(frame);
            transactionsRun.incrementAndGet();
            boolean committed = false;
            try {
                T result = work.get();
                committed = true;
                return result;
            } finally {
                frames.get().pop();
                for (ReentrantLock lock : frame.held) {
                    lock.unlock();
                }
                if (committed) {
                    frame.afterCommit.forEach(Runnable::run);
                }
            }
        }

        @Override
        public void afterCommit(Runnable action) {
            Deque<Frame> stack = frames.get();
            if (stack.isEmpty()) {
                action.run();
            } else {
                stack.peek().afterCommit.add(action);
            }
        }
    }

    static Set<String> codes(Collection<DisruptionAirport> airports) {
        Set<String> result = new HashSet<>();
        airports.forEach(a -> result.add(a.getAirportCode()));
        return result;
    }

    static Map<String, Integer> hops(Collection<DisruptionAirport> airports) {
        Map<String, Integer> result = new HashMap<>();
        airports.forEach(a -> result.put(a.getAirportCode(), a.getHop()));
        return result;
    }

    static Instant at(String time) {
        return Instant.parse(DAY + "T" + time + ":00Z");
    }

    static Duration minutes(long m) {
        return Duration.ofMinutes(m);
    }

    static <T> T supplied(Supplier<T> supplier) {
        return supplier.get();
    }
}
