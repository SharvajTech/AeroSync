package com.aerosync.propagation;

import com.aerosync.model.Aircraft;
import com.aerosync.model.AircraftStatus;
import com.aerosync.model.DataOrigin;
import com.aerosync.model.DependencyType;
import com.aerosync.model.FlightDependency;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.FlightInstanceStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.repository.FlightDependencyRepository;
import com.aerosync.repository.FlightInstanceRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Carries out an accepted, executable proposal on the operational network
 * ({@code flight_instances}, and rotation dependencies for a swap). Every
 * flight is checked against the version captured when the proposal was
 * generated before anything is changed: if any flight changed since, nothing
 * is written and a conflict is returned (an approval never overwrites a newer
 * state). Runs inside the caller's transaction.
 */
@Slf4j
@Component
public class ProposalExecutor {

    private static final DateTimeFormatter UTC_TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
            .withZone(ZoneOffset.UTC);

    public record Outcome(boolean applied, String conflict, List<String> changedFlightIds) {

        static Outcome conflict(String message) {
            return new Outcome(false, message, List.of());
        }
    }

    private final FlightInstanceRepository flights;
    private final FlightDependencyRepository dependencies;

    public ProposalExecutor(FlightInstanceRepository flights, FlightDependencyRepository dependencies) {
        this.flights = flights;
        this.dependencies = dependencies;
    }

    public Outcome apply(ResolutionProposal proposal) {
        Map<String, Object> changes = proposal.getPlannedChanges();
        String kind = String.valueOf(changes.get("kind"));
        return switch (kind) {
            case "DELAY" -> applyDelays(changes);
            case "AIRCRAFT_SWAP" -> applySwap(changes, proposal.getId());
            default -> throw new IllegalStateException("Proposal " + proposal.getId() + " (" + kind
                    + ") is advisory and cannot be executed");
        };
    }

    private Outcome applyDelays(Map<String, Object> changes) {
        List<Map<String, Object>> items = PlannedChanges.list(changes, "flights");
        List<FlightInstance> loaded = new ArrayList<>();
        for (Map<String, Object> item : items) {
            Optional<FlightInstance> flight = flights.findGraphFlightById(PlannedChanges.uuid(item, "flight_id"));
            String check = check(flight, PlannedChanges.longValue(item, "flight_version"), item.get("flight_number"));
            if (check != null) {
                return Outcome.conflict(check);
            }
            loaded.add(flight.get());
        }
        List<String> changed = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            setDelay(loaded.get(i), PlannedChanges.integer(items.get(i), "delay_minutes"));
            flights.save(loaded.get(i));
            changed.add(loaded.get(i).getFlightId().toString());
        }
        return new Outcome(true, null, changed);
    }

    /**
     * Exchanges the remaining rotations of two aircraft. Everything is
     * re-validated first, with the rules that produced the proposal
     * ({@link SwapFeasibility}); on any conflict nothing is written. The
     * writes happen in the caller's transaction, so a failure part-way rolls
     * all of them back, and the changed flights' versions make a concurrent
     * change of the same flights fail instead of interleaving.
     */
    private Outcome applySwap(Map<String, Object> changes, Long proposalId) {
        // ── 1. Re-validate (no write before this block is complete) ──────────
        Optional<FlightInstance> flight = flights.findGraphFlightById(PlannedChanges.uuid(changes, "flight_id"));
        Optional<FlightInstance> partner = flights.findGraphFlightById(PlannedChanges.uuid(changes, "swap_flight_id"));
        String check = check(flight, PlannedChanges.longValue(changes, "flight_version"), changes.get("flight_number"));
        if (check == null) {
            check = check(partner, PlannedChanges.longValue(changes, "swap_flight_version"),
                    changes.get("swap_flight_number"));
        }
        if (check != null) {
            return Outcome.conflict(check);
        }
        FlightInstance f = flight.get();
        FlightInstance g = partner.get();
        UUID aircraftFrom = PlannedChanges.uuid(changes, "aircraft_id_from");
        UUID aircraftTo = PlannedChanges.uuid(changes, "aircraft_id_to");
        if (f.getAircraft() == null || !aircraftFrom.equals(f.getAircraft().getAircraftId())
                || g.getAircraft() == null || !aircraftTo.equals(g.getAircraft().getAircraftId())) {
            return Outcome.conflict("The aircraft assignment changed since the proposal was generated");
        }
        Aircraft aircraftA = f.getAircraft();
        Aircraft aircraftX = g.getAircraft();
        if (aircraftX.getStatus() != AircraftStatus.ACTIVE) {
            return Outcome.conflict(aircraftX.getRegistration() + " is now " + aircraftX.getStatus());
        }
        if (aircraftA.getStatus() == AircraftStatus.RETIRED) {
            return Outcome.conflict(aircraftA.getRegistration() + " is RETIRED and cannot take over "
                    + g.getSchedule().getFlightNumber());
        }
        String airport = f.getSchedule().getOrigin().getIataCode();
        if (!airport.equals(g.getSchedule().getOrigin().getIataCode())) {
            return Outcome.conflict("The two flights no longer depart from the same airport");
        }
        Instant departureF = f.getSchedule().getScheduledDeparture();
        Instant departureG = g.getSchedule().getScheduledDeparture();
        // The partner aircraft must still be demonstrably there in time for the approved departure.
        Integer recordedTurnaround = changes.get("partner_turnaround_minutes") == null ? null
                : PlannedChanges.integer(changes, "partner_turnaround_minutes");
        int turnaround = recordedTurnaround == null ? PropagationSettings.defaults().defaultTurnaroundMinutes()
                : recordedTurnaround;
        SwapFeasibility.Result availability = SwapFeasibility.partnerAvailability(g,
                flights.findByAircraftInWindow(List.of(aircraftTo), departureF.minus(SwapFeasibility.LOOKBACK),
                        departureG.plusSeconds(1)), airport, turnaround, departureF);
        if (!availability.available()) {
            return Outcome.conflict(aircraftX.getRegistration() + " can no longer take over "
                    + f.getSchedule().getFlightNumber() + ": " + availability.rejection());
        }
        int flightDelayAfter = PlannedChanges.integer(changes, "flight_delay_after");
        Instant approvedDeparture = departureF.plus(Duration.ofMinutes(flightDelayAfter));
        if (availability.availability().availableAt().isAfter(approvedDeparture)) {
            return Outcome.conflict(aircraftX.getRegistration() + " is now ready at "
                    + UTC_TIME.format(availability.availability().availableAt()) + " UTC, after the approved departure of "
                    + f.getSchedule().getFlightNumber() + " at " + UTC_TIME.format(approvedDeparture) + " UTC");
        }
        // Whole remaining rotations: from f for the first aircraft, from g for the second.
        List<FlightInstance> suffixFrom = rotationFrom(aircraftFrom, departureF);
        List<FlightInstance> suffixTo = rotationFrom(aircraftTo, departureG);
        check = checkRotation(suffixFrom, f, aircraftA);
        if (check == null) {
            check = checkRotation(suffixTo, g, aircraftX);
        }
        if (check != null) {
            return Outcome.conflict(check);
        }
        Optional<FlightDependency> intoF = rotationInto(f.getFlightId());
        Optional<FlightDependency> intoG = rotationInto(g.getFlightId());
        List<FlightDependency> rotationEdgesFrom = rotationEdgesWithin(suffixFrom);
        List<FlightDependency> rotationEdgesTo = rotationEdgesWithin(suffixTo);

        // ── 2. Apply ────────────────────────────────────────────────────────
        List<String> changed = new ArrayList<>();
        for (FlightInstance leg : suffixFrom) {
            leg.setAircraft(aircraftX);
            flights.save(leg);
            changed.add(leg.getFlightId().toString());
        }
        for (FlightInstance leg : suffixTo) {
            leg.setAircraft(aircraftA);
            flights.save(leg);
            changed.add(leg.getFlightId().toString());
        }
        setDelay(f, flightDelayAfter);
        setDelay(g, PlannedChanges.integer(changes, "swap_flight_delay_after"));
        flights.save(f);
        flights.save(g);

        // Rotation edges within each exchanged rotation now describe the other aircraft.
        relabel(rotationEdgesFrom, aircraftX.getRegistration(), proposalId);
        relabel(rotationEdgesTo, aircraftA.getRegistration(), proposalId);
        // A's previous leg now continues to g; X's previous leg to f.
        intoF.ifPresent(edge -> rewire(edge, g, proposalId));
        intoG.ifPresent(edge -> rewire(edge, f, proposalId));
        log.info("event=aircraft_swap proposal={} flight={} partner={} aircraft_from={} aircraft_to={} legs_moved={}",
                proposalId, f.getSchedule().getFlightNumber(), g.getSchedule().getFlightNumber(),
                aircraftA.getRegistration(), aircraftX.getRegistration(), changed.size());
        return new Outcome(true, null, changed);
    }

    private List<FlightInstance> rotationFrom(UUID aircraftId, Instant from) {
        List<FlightInstance> legs = new ArrayList<>(flights.findByAircraftFrom(List.of(aircraftId), from));
        legs.sort(Comparator.comparing((FlightInstance leg) -> leg.getSchedule().getScheduledDeparture())
                .thenComparing(FlightInstance::getFlightId));
        return legs;
    }

    /** The rotation must start with the swapped flight and contain nothing that already started. */
    private static String checkRotation(List<FlightInstance> rotation, FlightInstance first, Aircraft aircraft) {
        if (rotation.isEmpty() || !rotation.get(0).getFlightId().equals(first.getFlightId())) {
            return "The rotation of " + aircraft.getRegistration() + " changed: "
                    + first.getSchedule().getFlightNumber() + " is no longer its next flight";
        }
        for (FlightInstance leg : rotation.subList(1, rotation.size())) {
            if (leg.getSchedule().getScheduledDeparture().equals(first.getSchedule().getScheduledDeparture())) {
                return aircraft.getRegistration() + " has two flights departing at the same time ("
                        + first.getSchedule().getFlightNumber() + ", " + leg.getSchedule().getFlightNumber() + ")";
            }
            if (!SwapFeasibility.reassignable(leg.getStatus()) && leg.getStatus() != FlightInstanceStatus.CANCELLED) {
                return "Flight " + leg.getSchedule().getFlightNumber() + " of " + aircraft.getRegistration() + " is "
                        + leg.getStatus() + "; the rotation cannot be exchanged";
            }
        }
        return null;
    }

    private List<FlightDependency> rotationEdgesWithin(List<FlightInstance> rotation) {
        Set<UUID> ids = new HashSet<>();
        rotation.forEach(leg -> ids.add(leg.getFlightId()));
        if (ids.isEmpty()) {
            return List.of();
        }
        return dependencies.findActiveOutgoing(ids).stream()
                .filter(d -> d.getDependencyType() == DependencyType.AIRCRAFT_ROTATION
                        && ids.contains(d.getTargetFlight().getFlightId()))
                .toList();
    }

    private void relabel(List<FlightDependency> edges, String registration, Long proposalId) {
        for (FlightDependency edge : edges) {
            Map<String, Object> metadata = new LinkedHashMap<>(edge.getMetadata() == null ? Map.of() : edge.getMetadata());
            if (metadata.containsKey("aircraft_registration")) {
                metadata.put("aircraft_registration", registration);
            }
            metadata.put("reassigned_by_proposal", proposalId);
            edge.setMetadata(metadata);
            dependencies.save(edge);
        }
    }

    private Optional<FlightDependency> rotationInto(UUID flightId) {
        return dependencies.findActiveIncoming(List.of(flightId)).stream()
                .filter(d -> d.getDependencyType() == DependencyType.AIRCRAFT_ROTATION)
                .findFirst();
    }

    private void rewire(FlightDependency edge, FlightInstance newTarget, Long proposalId) {
        edge.setActive(false);
        dependencies.save(edge);
        FlightInstance source = edge.getSourceFlight();
        Map<String, Object> metadata = new LinkedHashMap<>(edge.getMetadata() == null ? Map.of() : edge.getMetadata());
        long ground = Duration.between(source.getSchedule().getScheduledArrival(),
                newTarget.getSchedule().getScheduledDeparture()).toMinutes();
        if (metadata.containsKey("scheduled_ground_minutes")) {
            metadata.put("scheduled_ground_minutes", ground);
        }
        if (metadata.containsKey("slack_minutes")) {
            int minimum = edge.getMinimumConnectionMinutes() == null ? 0 : edge.getMinimumConnectionMinutes();
            metadata.put("slack_minutes", ground - minimum);
        }
        metadata.put("rewired_by_proposal", proposalId);
        Optional<FlightDependency> existing = dependencies.findBySourceFlight_FlightIdAndTargetFlight_FlightIdAndDependencyType(
                source.getFlightId(), newTarget.getFlightId(), DependencyType.AIRCRAFT_ROTATION);
        if (existing.isPresent()) {
            FlightDependency again = existing.get();
            again.setActive(true);
            again.setMetadata(metadata);
            dependencies.save(again);
            return;
        }
        dependencies.save(FlightDependency.builder()
                .sourceFlight(source)
                .targetFlight(newTarget)
                .dependencyType(DependencyType.AIRCRAFT_ROTATION)
                .impactWeight(edge.getImpactWeight())
                .minimumConnectionMinutes(edge.getMinimumConnectionMinutes())
                .metadata(metadata)
                .active(true)
                .dataOrigin(DataOrigin.MANUAL)
                .build());
    }

    private static String check(Optional<FlightInstance> flight, long expectedVersion, Object number) {
        if (flight.isEmpty()) {
            return "Flight " + number + " no longer exists";
        }
        FlightInstance instance = flight.get();
        long version = instance.getVersion() == null ? 0L : instance.getVersion();
        if (version != expectedVersion) {
            return "Flight " + number + " changed since the proposal was generated (version " + expectedVersion
                    + " -> " + version + ")";
        }
        FlightInstanceStatus status = instance.getStatus();
        if (status == FlightInstanceStatus.DEPARTED || status == FlightInstanceStatus.ARRIVED
                || status == FlightInstanceStatus.CANCELLED || status == FlightInstanceStatus.DIVERTED) {
            return "Flight " + number + " is " + status + " and can no longer be changed";
        }
        return null;
    }

    private static void setDelay(FlightInstance flight, int delay) {
        var schedule = flight.getSchedule();
        flight.setDelayMinutes(delay);
        flight.setEstimatedDeparture(schedule.getScheduledDeparture().plus(Duration.ofMinutes(delay)));
        flight.setEstimatedArrival(schedule.getScheduledArrival().plus(Duration.ofMinutes(delay)));
        if (delay > 0 && (flight.getStatus() == FlightInstanceStatus.SCHEDULED
                || flight.getStatus() == FlightInstanceStatus.DELAYED || flight.getStatus() == null)) {
            flight.setStatus(FlightInstanceStatus.DELAYED);
        } else if (delay == 0 && flight.getStatus() == FlightInstanceStatus.DELAYED) {
            flight.setStatus(FlightInstanceStatus.SCHEDULED);
        }
        Objects.requireNonNull(flight.getFlightId());
    }
}
