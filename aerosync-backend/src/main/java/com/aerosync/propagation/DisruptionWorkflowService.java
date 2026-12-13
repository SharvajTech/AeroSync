package com.aerosync.propagation;

import com.aerosync.datasource.DataSourcePolicy;
import com.aerosync.events.EventPublisher;
import com.aerosync.events.EventTypes;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.ResourceNotFoundException;
import com.aerosync.exception.StateConflictException;
import com.aerosync.model.Disruption;
import com.aerosync.model.Disruption.DisruptionSeverity;
import com.aerosync.model.Disruption.DisruptionStatus;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.Disruption.PropagationStatus;
import com.aerosync.model.DisruptionAirport;
import com.aerosync.model.DisruptionAirport.ProposalGenerationStatus;
import com.aerosync.model.DisruptionPropagation;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.ProposalDecision;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.PropagationPlanner.AirportImpact;
import com.aerosync.propagation.PropagationPlanner.Plan;
import com.aerosync.propagation.PropagationPlanner.PlannedFlight;
import com.aerosync.propagation.ProposalEngine.ProposalContext;
import com.aerosync.propagation.ProposalEngine.ProposalDraft;
import com.aerosync.propagation.ProposalEngine.UpstreamDecision;
import com.aerosync.repository.DisruptionAirportRepository;
import com.aerosync.repository.DisruptionPropagationRepository;
import com.aerosync.repository.DisruptionRepository;
import com.aerosync.repository.FlightInstanceRepository;
import com.aerosync.repository.ProposalDecisionRepository;
import com.aerosync.repository.ResolutionProposalRepository;
import com.aerosync.security.AuthenticatedUser;
import com.aerosync.service.DisruptionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The shared-disruption workflow on the operational network: reporting a
 * disruption, propagating it through the connected-flight graph and
 * generating airport-specific proposals.
 *
 * <p>Transaction boundaries are explicit ({@link TransactionRunner}): the
 * disruption is committed first, then the propagation, then each airport's
 * proposals in its own transaction. A failure in one step is recorded (status
 * FAILED and an event) and never undoes an earlier step or another airport.
 * Every step locks the disruption row first, so it never interleaves with a
 * decision on the same disruption. Nothing here executes an operational
 * action: proposals wait for a controller of their airport.</p>
 */
@Slf4j
@Service
public class DisruptionWorkflowService {

    public static final String ACTOR_SYSTEM = "SYSTEM";
    public static final int MIN_DELAY_MINUTES = 5;
    public static final int MAX_DELAY_MINUTES = 1440;

    public record ReportCommand(UUID flightId, DisruptionType type, Integer delayMinutes, DisruptionSeverity severity,
                                String description, String idempotencyKey) {
    }

    /** @param created false when an existing disruption was returned (repeated report) */
    public record ReportOutcome(Disruption disruption, boolean created) {
    }

    /** Result of refreshing one airport's proposals. */
    public record RefreshResult(String airportCode, int created, int superseded, ProposalGenerationStatus status,
                                boolean decisionSuperseded, String failure) {
    }

    private final DisruptionRepository disruptions;
    private final DisruptionAirportRepository airports;
    private final DisruptionPropagationRepository propagations;
    private final ResolutionProposalRepository proposals;
    private final ProposalDecisionRepository decisions;
    private final FlightInstanceRepository flights;
    private final NetworkData network;
    private final ProposalEngine.SwapCandidateFinder swaps;
    private final PropagationSettings settings;
    private final EventPublisher events;
    private final TransactionRunner transactions;
    private final DataSourcePolicy dataSourcePolicy;
    private final Clock clock;

    public DisruptionWorkflowService(DisruptionRepository disruptions, DisruptionAirportRepository airports,
                                     DisruptionPropagationRepository propagations,
                                     ResolutionProposalRepository proposals, ProposalDecisionRepository decisions,
                                     FlightInstanceRepository flights, NetworkData network,
                                     ProposalEngine.SwapCandidateFinder swaps, PropagationSettings settings,
                                     EventPublisher events, TransactionRunner transactions,
                                     DataSourcePolicy dataSourcePolicy, Clock clock) {
        this.disruptions = disruptions;
        this.airports = airports;
        this.propagations = propagations;
        this.proposals = proposals;
        this.decisions = decisions;
        this.flights = flights;
        this.network = network;
        this.swaps = swaps;
        this.settings = settings;
        this.events = events;
        this.transactions = transactions;
        this.dataSourcePolicy = dataSourcePolicy;
        this.clock = clock;
    }

    public PropagationSettings settings() {
        return settings;
    }

    // ── Reporting ───────────────────────────────────────────────────────────

    /**
     * Reports a disruption of an operational-network flight. Only a controller
     * of the flight's departure airport may report it. The same idempotency
     * key, or an open disruption of the same flight and type, returns the
     * existing disruption instead of creating a second one.
     */
    public ReportOutcome report(ReportCommand command, AuthenticatedUser user) {
        user.requireOperatorRole();
        validate(command);
        ReportOutcome outcome;
        try {
            outcome = transactions.inNewTransaction(() -> createOrFind(command, user));
        } catch (DuplicateReport duplicate) {
            outcome = winner(duplicate);
        }
        if (outcome.created()) {
            propagateAndPropose(outcome.disruption().getId());
            return new ReportOutcome(disruptions.findById(outcome.disruption().getId()).orElse(outcome.disruption()),
                    true);
        }
        return outcome;
    }

    /**
     * Opens a network disruption detected by the monitor (no user): the same
     * de-duplication applies; propagation and proposals follow.
     */
    public ReportOutcome reportDetected(ReportCommand command, String detectionRule, double confidence,
                                        String detectionKey) {
        validate(command);
        ReportOutcome outcome;
        try {
            outcome = transactions.inNewTransaction(() -> {
            Optional<ReportOutcome> existing = existing(command);
            if (existing.isPresent()) {
                return existing.get();
            }
            FlightInstance flight = flights.findGraphFlightById(command.flightId())
                    .orElseThrow(() -> new ResourceNotFoundException("Flight not found: " + command.flightId()));
            Disruption disruption = newDisruption(command, flight, DisruptionService.SOURCE_MONITOR, null);
            disruption.setDetectionRule(detectionRule);
            disruption.setDetectionKey(detectionKey);
            disruption.setConfidence(confidence);
            return new ReportOutcome(saveCreated(disruption, command), true);
            });
        } catch (DuplicateReport duplicate) {
            outcome = winner(duplicate);
        }
        if (outcome.created()) {
            propagateAndPropose(outcome.disruption().getId());
        }
        return outcome;
    }

    private void validate(ReportCommand command) {
        if (command.flightId() == null) {
            throw new InvalidRequestParameterException("flight_id is required");
        }
        if (command.type() == null) {
            throw new InvalidRequestParameterException("type is required");
        }
        if (command.delayMinutes() == null || command.delayMinutes() < MIN_DELAY_MINUTES
                || command.delayMinutes() > MAX_DELAY_MINUTES) {
            throw new InvalidRequestParameterException("delay_minutes must be between " + MIN_DELAY_MINUTES + " and "
                    + MAX_DELAY_MINUTES);
        }
        if (command.idempotencyKey() != null && (command.idempotencyKey().isBlank()
                || command.idempotencyKey().length() > 80)) {
            throw new InvalidRequestParameterException("idempotency_key must be 1 to 80 characters");
        }
        if (command.description() != null && command.description().length() > 255) {
            throw new InvalidRequestParameterException("description must be at most 255 characters");
        }
    }

    private ReportOutcome createOrFind(ReportCommand command, AuthenticatedUser user) {
        FlightInstance flight = flights.findGraphFlightById(command.flightId())
                .filter(f -> dataSourcePolicy.serves(f.getSchedule().getDataOrigin()))
                .orElseThrow(() -> new ResourceNotFoundException("Flight not found: " + command.flightId()));
        String origin = flight.getSchedule().getOrigin().getIataCode();
        String label = "Flight " + flight.getSchedule().getFlightNumber();
        // 403 before anything else is revealed about the flight.
        user.scope().requireOperate(origin, label);
        Optional<ReportOutcome> existing = existing(command);
        if (existing.isPresent()) {
            return existing.get();
        }
        NetworkFlight snapshot = NetworkFlight.of(flight);
        if (!snapshot.open()) {
            throw new StateConflictException("invalid_state", label + " is " + snapshot.status()
                    + "; a disruption can only be reported for a flight that has not departed");
        }
        Disruption disruption = newDisruption(command, flight, DisruptionService.SOURCE_MANUAL, user.username());
        return new ReportOutcome(saveCreated(disruption, command), true);
    }

    private Optional<ReportOutcome> existing(ReportCommand command) {
        if (command.idempotencyKey() != null) {
            Optional<Disruption> byKey = disruptions.findByIdempotencyKey(command.idempotencyKey());
            if (byKey.isPresent()) {
                if (!command.flightId().equals(byKey.get().getFlightInstanceId())) {
                    throw new StateConflictException("idempotency_conflict",
                            "This idempotency key was already used for another flight");
                }
                return Optional.of(new ReportOutcome(byKey.get(), false));
            }
        }
        List<Disruption> open = disruptions.findByFlightInstanceIdAndTypeAndStatusIn(command.flightId(), command.type(),
                Disruption.OPEN_STATUSES);
        return open.stream().min(Comparator.comparing(Disruption::getId)).map(d -> new ReportOutcome(d, false));
    }

    private Disruption newDisruption(ReportCommand command, FlightInstance flight, String source, String reportedBy) {
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneId.systemDefault()));
        String origin = flight.getSchedule().getOrigin().getIataCode();
        String destination = flight.getSchedule().getDestination().getIataCode();
        String number = flight.getSchedule().getFlightNumber();
        DisruptionSeverity severity = command.severity() != null ? command.severity()
                : severityFor(command.delayMinutes());
        String description = command.description() != null && !command.description().isBlank()
                ? command.description().trim()
                : label(command.type()) + " on " + number + " " + origin + "→" + destination + ": "
                        + command.delayMinutes() + " min expected";
        return Disruption.builder()
                .flightId(number)
                .flightInstanceId(flight.getFlightId())
                .type(command.type())
                .status(DisruptionStatus.DETECTED)
                .description(description)
                .delayMinutes(command.delayMinutes())
                .detectedAt(now)
                .updatedAt(now)
                .severity(severity)
                .confidence(1.0)
                .detectionSource(source)
                .reportedBy(reportedBy)
                .dataOrigin(flight.getSchedule().getDataOrigin())
                .originAirport(origin)
                .destinationAirport(destination)
                .lastObservedAt(now)
                .rejectionCount(0)
                .idempotencyKey(command.idempotencyKey())
                .propagationStatus(PropagationStatus.PENDING)
                .propagationMaxDepth(settings.maxDepth())
                .build();
    }

    private Disruption saveCreated(Disruption disruption, ReportCommand command) {
        Disruption saved;
        try {
            saved = disruptions.saveAndFlush(disruption);
        } catch (DataIntegrityViolationException e) {
            // Another session created it with the same key at the same moment. This
            // transaction is aborted now; the winner is read in a fresh one.
            if (command.idempotencyKey() != null) {
                throw new DuplicateReport(command.idempotencyKey(), e);
            }
            throw e;
        }
        Map<String, Object> payload = disruptionPayload(saved);
        events.publish(EventTypes.DISRUPTION_CREATED, saved.getId(), null, saved.getOriginAirport(), 0,
                actorOf(saved), label(saved.getType()) + " reported on " + saved.getFlightId() + " at "
                        + saved.getOriginAirport() + " (" + saved.getDelayMinutes() + " min)",
                payload, Set.of(saved.getOriginAirport()));
        log.info("event=network_disruption_created id={} flight={} airport={} type={} delay={} source={}",
                saved.getId(), saved.getFlightId(), saved.getOriginAirport(), saved.getType(), saved.getDelayMinutes(),
                saved.getDetectionSource());
        return saved;
    }

    /** Thrown inside the creating transaction when a concurrent report with the same key won. */
    static final class DuplicateReport extends RuntimeException {
        final String idempotencyKey;

        DuplicateReport(String idempotencyKey, Throwable cause) {
            super("duplicate report", cause, false, false);
            this.idempotencyKey = idempotencyKey;
        }
    }

    private ReportOutcome winner(DuplicateReport duplicate) {
        return transactions.inNewTransaction(() -> disruptions.findByIdempotencyKey(duplicate.idempotencyKey)
                .map(d -> new ReportOutcome(d, false))
                .orElseThrow(() -> new StateConflictException("idempotency_conflict",
                        "A concurrent report with the same idempotency key failed; retry")));
    }

    // ── Propagation and proposals ───────────────────────────────────────────

    /** Propagates the disruption, then generates proposals airport by airport (hop order). */
    public void propagateAndPropose(long disruptionId) {
        if (!propagateIsolated(disruptionId)) {
            return;
        }
        refreshAirports(disruptionId, 0);
    }

    /** Re-propagates (expected delays after decisions), then refreshes airports from {@code fromHop} on. */
    public void afterDecision(long disruptionId, int fromHop) {
        propagateIsolated(disruptionId);
        refreshAirports(disruptionId, fromHop);
    }

    /** Refreshes the proposals of every involved airport with hop >= {@code fromHop}, each in its own transaction. */
    public List<RefreshResult> refreshAirports(long disruptionId, int fromHop) {
        List<RefreshResult> results = new ArrayList<>();
        List<DisruptionAirport> involved = transactions.inNewTransaction(
                () -> airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId));
        for (DisruptionAirport airport : involved) {
            if (airport.getHop() >= fromHop) {
                results.add(refreshAirportIsolated(disruptionId, airport.getAirportCode(), ACTOR_SYSTEM));
            }
        }
        return results;
    }

    /** Propagation in its own transaction; a failure is recorded on the disruption. */
    boolean propagateIsolated(long disruptionId) {
        try {
            transactions.inNewTransaction(() -> propagate(disruptionId));
            return true;
        } catch (RuntimeException e) {
            log.warn("event=propagation_failed disruption={} reason={}", disruptionId, e.toString());
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            transactions.inNewTransaction(() -> {
                disruptions.findByIdForUpdate(disruptionId).ifPresent(d -> {
                    d.setPropagationStatus(PropagationStatus.FAILED);
                    d.setPropagationNote(truncate("Propagation failed: " + reason, 500));
                    d.setUpdatedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
                    disruptions.save(d);
                    events.publish(EventTypes.PROPAGATION_FAILED, d.getId(), null, d.getOriginAirport(), 0,
                            ACTOR_SYSTEM, "Propagation of " + d.getFlightId() + " failed; the disruption is kept",
                            Map.of("reason", truncate(reason, 300)), audience(d));
                });
            });
            return false;
        }
    }

    /**
     * Computes the propagation (applying every accepted decision) and stores
     * it: one record per reached flight, one row per involved airport.
     * Idempotent: running it again updates the same rows.
     */
    Plan propagate(long disruptionId) {
        Disruption disruption = lockNetwork(disruptionId);
        NetworkFlight root = network.flights(List.of(disruption.getFlightInstanceId())).get(disruption.getFlightInstanceId());
        if (root == null) {
            throw new IllegalStateException("The disrupted flight no longer exists");
        }
        List<ResolutionProposal> all = proposals.findByDisruptionIdOrderByIdAsc(disruptionId);
        Plan plan = PropagationPlanner.plan(root, disruption.getDelayMinutes(), depthSettings(disruption),
                DecisionEffects.from(all), network);

        Instant now = Instant.now(clock);
        boolean first = disruption.getPropagationStatus() != PropagationStatus.COMPLETE;
        Map<UUID, DisruptionPropagation> stored = new HashMap<>();
        for (DisruptionPropagation record : propagations.findByDisruptionIdOrderByHopAscIdAsc(disruptionId)) {
            stored.put(record.getFlightId(), record);
        }
        List<Map<String, Object>> changed = new ArrayList<>();
        Set<UUID> planned = new HashSet<>();
        for (PlannedFlight flight : plan.flights()) {
            planned.add(flight.flightId());
            DisruptionPropagation record = stored.get(flight.flightId());
            boolean isNew = record == null;
            if (isNew) {
                record = DisruptionPropagation.builder()
                        .disruptionId(disruptionId)
                        .flightId(flight.flightId())
                        .createdAt(now)
                        .build();
            }
            Integer previousDelay = record.getExpectedDelayMinutes();
            record.setFlightNumber(flight.flight().flightNumber());
            record.setAirportCode(flight.flight().origin());
            record.setArrivalAirportCode(flight.flight().destination());
            record.setHop(flight.hop());
            record.setParentFlightId(flight.parentFlightId());
            record.setViaDependencyId(flight.via() == null ? null : flight.via().dependencyId());
            record.setDependencyType(flight.via() == null ? null : flight.via().type());
            record.setPath(flight.path().stream().map(UUID::toString).toList());
            record.setPathImpactWeight(flight.pathImpactWeight());
            record.setSlackMinutes(flight.slackMinutes());
            record.setExpectedDelayMinutes(flight.expectedDelayMinutes());
            record.setFlightStatus(flight.flight().status() == null ? null : flight.flight().status().name());
            record.setImpactNote(truncate(flight.note(), 300));
            record.setUpdatedAt(now);
            propagations.save(record);
            if (isNew || !Objects.equals(previousDelay, flight.expectedDelayMinutes())) {
                changed.add(Map.of("flight_id", flight.flightId().toString(),
                        "flight_number", flight.flight().flightNumber(),
                        "hop", flight.hop(),
                        "expected_delay_minutes", flight.expectedDelayMinutes()));
            }
        }
        for (DisruptionPropagation record : stored.values()) {
            if (!planned.contains(record.getFlightId()) && record.getExpectedDelayMinutes() != 0) {
                record.setExpectedDelayMinutes(0);
                record.setImpactNote("No longer reached by the disruption");
                record.setUpdatedAt(now);
                propagations.save(record);
                changed.add(Map.of("flight_id", record.getFlightId().toString(),
                        "flight_number", record.getFlightNumber(), "hop", record.getHop(),
                        "expected_delay_minutes", 0));
            }
        }

        Map<String, DisruptionAirport> storedAirports = new HashMap<>();
        for (DisruptionAirport airport : airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId)) {
            storedAirports.put(airport.getAirportCode(), airport);
        }
        for (AirportImpact impact : plan.airports()) {
            DisruptionAirport airport = storedAirports.get(impact.airportCode());
            if (airport == null) {
                airport = DisruptionAirport.builder()
                        .disruptionId(disruptionId)
                        .airportCode(impact.airportCode())
                        .proposalStatus(ProposalGenerationStatus.PENDING)
                        .createdAt(now)
                        .build();
                storedAirports.put(impact.airportCode(), airport);
            }
            airport.setHop(airport.getHop() == null ? impact.hop() : Math.min(airport.getHop(), impact.hop()));
            airport.setInvolvement(airport.getInvolvement() == null ? impact.involvement()
                    : airport.getInvolvement().merge(impact.involvement()));
            airport.setAffectedFlights(impact.affectedFlights());
            airport.setMaxExpectedDelayMinutes(impact.maxExpectedDelayMinutes());
            airport.setUpdatedAt(now);
            airports.save(airport);
        }

        disruption.setPropagationStatus(PropagationStatus.COMPLETE);
        disruption.setPropagatedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
        disruption.setPropagationNote(plan.notes().isEmpty() ? null : truncate(String.join("; ", plan.notes()), 500));
        disruption.setUpdatedAt(disruption.getPropagatedAt());
        disruptions.save(disruption);

        Set<String> audience = new LinkedHashSet<>(storedAirports.keySet());
        if (first) {
            List<Map<String, Object>> involved = new ArrayList<>();
            for (AirportImpact impact : plan.airports()) {
                involved.add(Map.of("airport", impact.airportCode(), "hop", impact.hop(),
                        "involvement", impact.involvement().name(), "affected_flights", impact.affectedFlights(),
                        "max_expected_delay_minutes", impact.maxExpectedDelayMinutes()));
            }
            Map<String, Object> payload = disruptionPayload(disruption);
            payload.put("airports", involved);
            payload.put("flights", plan.flights().size());
            payload.put("max_depth", plan.maxDepth());
            payload.put("depth_limit_reached", plan.depthLimitReached());
            events.publish(EventTypes.DISRUPTION_PROPAGATED, disruptionId, null, disruption.getOriginAirport(), 0,
                    ACTOR_SYSTEM, disruption.getFlightId() + " disruption propagated to " + plan.airports().size()
                            + " airport(s), " + plan.flights().size() + " flight(s), up to hop " + plan.maxDepth(),
                    payload, audience);
            log.info("event=propagation disruption={} airports={} flights={} depth={} depth_limit_reached={}",
                    disruptionId, plan.airports().size(), plan.flights().size(), plan.maxDepth(),
                    plan.depthLimitReached());
        } else if (!changed.isEmpty()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("changed_flights", changed);
            events.publish(EventTypes.PROPAGATION_UPDATED, disruptionId, null, null, null, ACTOR_SYSTEM,
                    "Expected delays updated for " + changed.size() + " flight(s) of the " + disruption.getFlightId()
                            + " disruption", payload, audience);
        }
        return plan;
    }

    /** Proposal refresh in its own transaction; a failure is recorded for that airport only. */
    public RefreshResult refreshAirportIsolated(long disruptionId, String airportCode, String actor) {
        try {
            return transactions.inNewTransaction(() -> refreshAirport(disruptionId, airportCode, actor));
        } catch (RuntimeException e) {
            log.warn("event=proposal_generation_failed disruption={} airport={} reason={}", disruptionId, airportCode,
                    e.toString());
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            transactions.inNewTransaction(() -> {
                Disruption disruption = disruptions.findByIdForUpdate(disruptionId).orElse(null);
                if (disruption == null) {
                    return;
                }
                airports.findByDisruptionIdAndAirportCode(disruptionId, airportCode).ifPresent(airport -> {
                    airport.setProposalStatus(ProposalGenerationStatus.FAILED);
                    airport.setProposalNote(truncate("Proposal generation failed: " + reason, 500));
                    airport.setUpdatedAt(Instant.now(clock));
                    airports.save(airport);
                    events.publish(EventTypes.PROPOSAL_GENERATION_FAILED, disruptionId, null, airportCode,
                            airport.getHop(), ACTOR_SYSTEM, "Proposals for " + airportCode + " could not be generated; "
                                    + "the disruption and other airports are not affected",
                            Map.of("reason", truncate(reason, 300)), Set.of(airportCode));
                });
            });
            return new RefreshResult(airportCode, 0, 0, ProposalGenerationStatus.FAILED, false, reason);
        }
    }

    /**
     * Brings one airport's proposals in line with the current assumptions:
     * pending proposals generated from other assumptions are superseded,
     * accepted ones that are no longer valid are superseded (and that is
     * recorded as a decision change), and new proposals are generated for the
     * airport's affected flights that have no decision yet. Idempotent.
     */
    RefreshResult refreshAirport(long disruptionId, String airportCode, String actor) {
        Disruption disruption = lockNetwork(disruptionId);
        DisruptionAirport airport = airports.findByDisruptionIdAndAirportCode(disruptionId, airportCode)
                .orElseThrow(() -> new ResourceNotFoundException("Airport " + airportCode
                        + " is not involved in disruption " + disruptionId));
        Instant now = Instant.now(clock);
        List<ResolutionProposal> all = proposals.findByDisruptionIdOrderByIdAsc(disruptionId);
        if (disruption.getStatus() == DisruptionStatus.RESOLVED) {
            int superseded = supersedePending(disruption, airport, all, null, "The disruption was resolved", now);
            airport.setProposalStatus(ProposalGenerationStatus.NONE_NEEDED);
            airport.setProposalNote("The disruption was resolved");
            airport.setUpdatedAt(now);
            airports.save(airport);
            return new RefreshResult(airportCode, 0, superseded, airport.getProposalStatus(), false, null);
        }
        int hop = airport.getHop();
        NetworkFlight root = network.flights(List.of(disruption.getFlightInstanceId())).get(disruption.getFlightInstanceId());
        if (root == null) {
            throw new IllegalStateException("The disrupted flight no longer exists");
        }
        String fingerprint = BasisFingerprint.of(disruption, hop, all);
        DecisionEffects effects = DecisionEffects.from(all);
        Plan plan = PropagationPlanner.plan(root, disruption.getDelayMinutes(), depthSettings(disruption), effects,
                network);
        List<UpstreamDecision> upstream = BasisFingerprint.upstreamInEffect(hop, all).stream()
                .map(p -> new UpstreamDecision(p.getId(), p.getAirportCode(), p.getHop(), p.getActionType(),
                        p.getTitle(), p.getStatus().name(), p.getDecidedBy(), p.getDecidedAt()))
                .toList();
        List<ResolutionProposal> local = all.stream().filter(p -> p.getAirportCode().equals(airportCode)).toList();

        // What this airport would be offered from scratch under the current upstream
        // assumptions, ignoring its own decisions: an accepted proposal stays valid
        // only if it is still among these.
        Set<String> freshKeys = new HashSet<>();
        if (local.stream().anyMatch(p -> p.getStatus() == ProposalStatus.ACCEPTED
                && !fingerprint.equals(p.getBasisFingerprint()))) {
            DecisionEffects upstreamOnly = effectsWithout(all, airportCode);
            Plan fresh = PropagationPlanner.plan(root, disruption.getDelayMinutes(), depthSettings(disruption),
                    upstreamOnly, network);
            for (ProposalDraft draft : ProposalEngine.generate(new ProposalContext(disruptionId, disruption.getType(),
                    airportCode, hop, fresh, upstreamOnly, upstream, Set.of(), Set.of(), settings, swaps, network))) {
                freshKeys.add(draft.actionKey());
            }
        }

        int superseded = 0;
        boolean decisionSuperseded = false;
        List<Long> supersededIds = new ArrayList<>();
        for (ResolutionProposal proposal : local) {
            if (fingerprint.equals(proposal.getBasisFingerprint())) {
                continue;
            }
            if (proposal.getStatus() == ProposalStatus.PENDING) {
                supersede(proposal, "Assumptions changed (an upstream decision or the disruption was updated)", now);
                supersededIds.add(proposal.getId());
                superseded++;
            } else if (proposal.getStatus() == ProposalStatus.ACCEPTED) {
                if (freshKeys.contains(proposal.getActionKey())) {
                    // Still valid under the new assumptions.
                    proposal.setBasisFingerprint(fingerprint);
                    proposal.setUpdatedAt(now);
                    proposals.save(proposal);
                } else {
                    supersede(proposal, "No longer valid: an upstream decision changed the expected delay", now);
                    recordDecision(proposal, ProposalStatus.SUPERSEDED, ACTOR_SYSTEM, proposal.getSupersededReason(), now);
                    events.publish(EventTypes.DECISION_SUPERSEDED, disruptionId, proposal.getId(), airportCode, hop,
                            ACTOR_SYSTEM, "Accepted proposal \"" + proposal.getTitle() + "\" at " + airportCode
                                    + " is no longer valid after an upstream change",
                            proposalPayload(proposal), downstreamAudience(disruptionId, airportCode, hop));
                    decisionSuperseded = true;
                    superseded++;
                }
            }
        }
        if (!supersededIds.isEmpty()) {
            events.publish(EventTypes.PROPOSALS_SUPERSEDED, disruptionId, null, airportCode, hop, ACTOR_SYSTEM,
                    supersededIds.size() + " pending proposal(s) at " + airportCode + " superseded after an upstream "
                            + "change", Map.of("proposal_ids", supersededIds), Set.of(airportCode));
        }

        // Generate for flights without a decision in effect.
        List<ResolutionProposal> current = proposals.findByDisruptionIdAndAirportCodeOrderByIdAsc(disruptionId, airportCode);
        Set<UUID> decided = new HashSet<>();
        Set<String> rejected = new HashSet<>();
        Set<String> existingKeys = new HashSet<>();
        int revision = 0;
        for (ResolutionProposal proposal : current) {
            revision = Math.max(revision, proposal.getRevision());
            if (proposal.isInEffect()) {
                proposal.getAffectedFlightIds().forEach(id -> decided.add(UUID.fromString(id)));
            }
            if (fingerprint.equals(proposal.getBasisFingerprint())) {
                existingKeys.add(proposal.getActionKey());
                if (proposal.getStatus() == ProposalStatus.REJECTED) {
                    rejected.add(proposal.getActionKey());
                }
            }
        }
        // Decisions of this airport stay assumptions for its own other flights.
        List<ProposalDraft> drafts = ProposalEngine.generate(new ProposalContext(disruptionId, disruption.getType(),
                airportCode, hop, plan, effects, upstream, decided, rejected, settings, swaps, network));
        // The fingerprint only covers upstream decisions, so a decision at this airport (e.g. a swap that removes
        // most of the delay) leaves pending proposals computed from the old delays on the same basis: supersede
        // those that would no longer be offered.
        Set<String> draftKeys = new HashSet<>();
        drafts.forEach(d -> draftKeys.add(d.actionKey()));
        List<Long> outdatedIds = new ArrayList<>();
        for (ResolutionProposal proposal : current) {
            if (proposal.getStatus() == ProposalStatus.PENDING && fingerprint.equals(proposal.getBasisFingerprint())
                    && !draftKeys.contains(proposal.getActionKey())
                    && proposal.getAffectedFlightIds().stream().noneMatch(id -> decided.contains(UUID.fromString(id)))) {
                supersede(proposal, "No longer applies: a decision changed the expected delays at " + airportCode, now);
                outdatedIds.add(proposal.getId());
                superseded++;
            }
        }
        if (!outdatedIds.isEmpty()) {
            events.publish(EventTypes.PROPOSALS_SUPERSEDED, disruptionId, null, airportCode, hop, ACTOR_SYSTEM,
                    outdatedIds.size() + " pending proposal(s) at " + airportCode + " superseded: they no longer "
                            + "apply after a decision", Map.of("proposal_ids", outdatedIds), Set.of(airportCode));
        }
        boolean newBasis = !fingerprint.equals(airport.getBasisFingerprint());
        int nextRevision = revision == 0 ? 1 : (newBasis ? revision + 1 : revision);
        List<Map<String, Object>> upstreamMaps = upstream.stream().map(UpstreamDecision::toMap).toList();
        List<Long> createdIds = new ArrayList<>();
        for (ProposalDraft draft : drafts) {
            if (existingKeys.contains(draft.actionKey())) {
                continue;
            }
            ResolutionProposal saved = proposals.save(ResolutionProposal.builder()
                    .disruptionId(disruptionId)
                    .airportCode(airportCode)
                    .hop(hop)
                    .revision(nextRevision)
                    .actionType(draft.actionType())
                    .actionKey(draft.actionKey())
                    .title(truncate(draft.title(), 200))
                    .reason(truncate(draft.reason(), 1000))
                    .affectedFlightIds(new ArrayList<>(draft.affectedFlightIds()))
                    .expectedImpact(new LinkedHashMap<>(draft.expectedImpact()))
                    .tradeOffs(new ArrayList<>(draft.tradeOffs()))
                    .constraintsChecked(new ArrayList<>(draft.constraints()))
                    .upstreamDecisions(new ArrayList<>(upstreamMaps))
                    .plannedChanges(new LinkedHashMap<>(draft.plannedChanges()))
                    .executable(draft.executable())
                    .status(ProposalStatus.PENDING)
                    .basisFingerprint(fingerprint)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            createdIds.add(saved.getId());
            existingKeys.add(draft.actionKey());
        }

        boolean anyLocal = proposals.findByDisruptionIdAndAirportCodeOrderByIdAsc(disruptionId, airportCode).stream()
                .anyMatch(p -> p.getStatus() == ProposalStatus.PENDING || p.isInEffect());
        airport.setBasisFingerprint(fingerprint);
        airport.setProposalStatus(anyLocal ? ProposalGenerationStatus.GENERATED : ProposalGenerationStatus.NONE_NEEDED);
        airport.setProposalNote(anyLocal ? null : noActionNote(plan, airportCode, upstream));
        airport.setUpdatedAt(now);
        airports.save(airport);

        if (!createdIds.isEmpty()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("proposal_ids", createdIds);
            payload.put("revision", nextRevision);
            payload.put("upstream_decisions", upstreamMaps);
            events.publish(EventTypes.PROPOSALS_GENERATED, disruptionId, null, airportCode, hop, actor,
                    createdIds.size() + " proposal(s) for " + airportCode + " (hop " + hop + ")"
                            + (upstream.isEmpty() ? "" : ", based on " + upstream.size() + " upstream decision(s)"),
                    payload, Set.of(airportCode));
            if (disruption.getStatus() == DisruptionStatus.DETECTED) {
                changeStatus(disruption, DisruptionStatus.PROPOSED, "Resolution proposals are waiting for decisions");
                if (disruption.getProposedAt() == null) {
                    disruption.setProposedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
                }
                disruptions.save(disruption);
            }
        }
        return new RefreshResult(airportCode, createdIds.size(), superseded, airport.getProposalStatus(),
                decisionSuperseded, null);
    }

    // ── Resolution ──────────────────────────────────────────────────────────

    /** Closes a network disruption (a controller of the origin airport); pending proposals are superseded. */
    public Disruption resolve(long disruptionId, String note, AuthenticatedUser user) {
        user.requireOperatorRole();
        Disruption result = transactions.inNewTransaction(() -> {
            Disruption disruption = lockNetwork(disruptionId);
            user.scope().requireOperate(disruption.getOriginAirport(), "Disruption " + disruptionId);
            if (disruption.getStatus() == DisruptionStatus.RESOLVED) {
                throw new StateConflictException("invalid_state", "Disruption " + disruptionId + " is already resolved",
                        Map.of("status", disruption.getStatus().name()));
            }
            Instant now = Instant.now(clock);
            List<ResolutionProposal> all = proposals.findByDisruptionIdOrderByIdAsc(disruptionId);
            for (DisruptionAirport airport : airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId)) {
                supersedePending(disruption, airport, all, null, "The disruption was resolved", now);
            }
            disruption.setResolvedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
            disruption.setResolutionNote(note == null || note.isBlank() ? "Resolved by " + user.username()
                    : truncate(note.trim(), 255));
            changeStatus(disruption, DisruptionStatus.RESOLVED, "Resolved by " + user.username());
            disruptions.save(disruption);
            return disruption;
        });
        refreshAirports(disruptionId, 0);
        return result;
    }

    // ── Shared helpers (also used by the decision service) ──────────────────

    Disruption lockNetwork(long disruptionId) {
        Disruption disruption = disruptions.findByIdForUpdate(disruptionId)
                .orElseThrow(() -> new ResourceNotFoundException("Disruption not found: " + disruptionId));
        if (!disruption.isNetwork()) {
            throw new StateConflictException("not_network", "Disruption " + disruptionId
                    + " belongs to the single-flight resolution engine (/api/agents)");
        }
        return disruption;
    }

    PropagationSettings depthSettings(Disruption disruption) {
        int depth = disruption.getPropagationMaxDepth() == null ? settings.maxDepth() : disruption.getPropagationMaxDepth();
        return depth == settings.maxDepth() ? settings : settings.withMaxDepth(depth);
    }

    void changeStatus(Disruption disruption, DisruptionStatus status, String why) {
        if (disruption.getStatus() == status) {
            return;
        }
        DisruptionStatus previous = disruption.getStatus();
        disruption.setStatus(status);
        disruption.setUpdatedAt(LocalDateTime.now(clock.withZone(ZoneId.systemDefault())));
        Map<String, Object> payload = disruptionPayload(disruption);
        payload.put("previous_status", previous == null ? null : previous.name());
        events.publish(EventTypes.DISRUPTION_STATUS_CHANGED, disruption.getId(), null, null, null, ACTOR_SYSTEM,
                disruption.getFlightId() + " disruption is now " + status.name().toLowerCase() + ": " + why,
                payload, audience(disruption));
    }

    void supersede(ResolutionProposal proposal, String reason, Instant now) {
        proposal.setStatus(ProposalStatus.SUPERSEDED);
        proposal.setSupersededAt(now);
        proposal.setSupersededReason(truncate(reason, 500));
        proposal.setUpdatedAt(now);
        proposals.save(proposal);
    }

    int supersedePending(Disruption disruption, DisruptionAirport airport, List<ResolutionProposal> all,
                         Set<UUID> onlyFlights, String reason, Instant now) {
        List<Long> ids = new ArrayList<>();
        for (ResolutionProposal proposal : all) {
            if (proposal.getAirportCode().equals(airport.getAirportCode()) && proposal.getStatus() == ProposalStatus.PENDING
                    && (onlyFlights == null || proposal.getAffectedFlightIds().stream()
                    .anyMatch(id -> onlyFlights.contains(UUID.fromString(id))))) {
                supersede(proposal, reason, now);
                ids.add(proposal.getId());
            }
        }
        if (!ids.isEmpty()) {
            events.publish(EventTypes.PROPOSALS_SUPERSEDED, disruption.getId(), null, airport.getAirportCode(),
                    airport.getHop(), ACTOR_SYSTEM, ids.size() + " pending proposal(s) at " + airport.getAirportCode()
                            + " superseded: " + reason, Map.of("proposal_ids", ids, "reason", reason),
                    Set.of(airport.getAirportCode()));
        }
        return ids.size();
    }

    void recordDecision(ResolutionProposal proposal, ProposalStatus decision, String actor, String reason, Instant now) {
        recordDecision(proposal, decision, actor, reason, now,
                proposal.getVersion() == null ? 0L : proposal.getVersion());
    }

    /** @param decidedOnVersion the proposal version the decision was made on */
    void recordDecision(ResolutionProposal proposal, ProposalStatus decision, String actor, String reason, Instant now,
                        long decidedOnVersion) {
        decisions.save(ProposalDecision.builder()
                .proposalId(proposal.getId())
                .disruptionId(proposal.getDisruptionId())
                .airportCode(proposal.getAirportCode())
                .decision(decision)
                .actor(actor)
                .reason(reason == null ? null : truncate(reason, 1000))
                .proposalVersion(decidedOnVersion)
                .createdAt(now)
                .build());
    }

    /** All airports involved in the disruption (at least its origin). */
    Set<String> audience(Disruption disruption) {
        Set<String> result = new LinkedHashSet<>();
        result.add(disruption.getOriginAirport());
        for (DisruptionAirport airport : airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruption.getId())) {
            result.add(airport.getAirportCode());
        }
        return result;
    }

    /** The deciding airport and every airport downstream of it (larger hop): who must see a decision. */
    Set<String> downstreamAudience(long disruptionId, String airportCode, int hop) {
        Set<String> result = new LinkedHashSet<>();
        result.add(airportCode);
        for (DisruptionAirport airport : airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId)) {
            if (airport.getHop() > hop) {
                result.add(airport.getAirportCode());
            }
        }
        return result;
    }

    static Map<String, Object> proposalPayload(ResolutionProposal proposal) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("proposal_id", proposal.getId());
        payload.put("airport", proposal.getAirportCode());
        payload.put("hop", proposal.getHop());
        payload.put("action_type", proposal.getActionType().name());
        payload.put("title", proposal.getTitle());
        payload.put("status", proposal.getStatus().name());
        payload.put("version", proposal.getVersion());
        payload.put("decided_by", proposal.getDecidedBy());
        payload.put("reason", proposal.getDecisionReason());
        payload.put("affected_flight_ids", proposal.getAffectedFlightIds());
        return payload;
    }

    static Map<String, Object> disruptionPayload(Disruption disruption) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("disruption_id", disruption.getId());
        payload.put("flight_number", disruption.getFlightId());
        payload.put("flight_id", disruption.getFlightInstanceId() == null ? null
                : disruption.getFlightInstanceId().toString());
        payload.put("origin", disruption.getOriginAirport());
        payload.put("destination", disruption.getDestinationAirport());
        payload.put("type", disruption.getType() == null ? null : disruption.getType().name());
        payload.put("status", disruption.getStatus() == null ? null : disruption.getStatus().name());
        payload.put("severity", disruption.getSeverity() == null ? null : disruption.getSeverity().name());
        payload.put("delay_minutes", disruption.getDelayMinutes());
        return payload;
    }

    /** Effects of all decisions except the given airport's (to check its accepted proposals afresh). */
    private static DecisionEffects effectsWithout(List<ResolutionProposal> all, String airportCode) {
        return DecisionEffects.from(all.stream().filter(p -> !p.getAirportCode().equals(airportCode)).toList());
    }

    private static String noActionNote(Plan plan, String airportCode, List<UpstreamDecision> upstream) {
        Optional<AirportImpact> impact = plan.airport(airportCode);
        if (impact.isEmpty()) {
            return "No longer reached by the disruption";
        }
        if (impact.get().maxExpectedDelayMinutes() == 0) {
            return upstream.isEmpty() ? "Expected delays are absorbed by schedule slack"
                    : "No delay expected here after " + upstream.size() + " upstream decision(s)";
        }
        return "No local action available; see the affected flights";
    }

    static DisruptionSeverity severityFor(int delayMinutes) {
        if (delayMinutes >= 180) {
            return DisruptionSeverity.CRITICAL;
        }
        if (delayMinutes >= 90) {
            return DisruptionSeverity.HIGH;
        }
        if (delayMinutes >= 30) {
            return DisruptionSeverity.MEDIUM;
        }
        return DisruptionSeverity.LOW;
    }

    private static String actorOf(Disruption disruption) {
        return disruption.getReportedBy() != null ? disruption.getReportedBy() : ACTOR_SYSTEM;
    }

    private static String label(DisruptionType type) {
        return ProposalEngine.label(type.name());
    }

    static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
