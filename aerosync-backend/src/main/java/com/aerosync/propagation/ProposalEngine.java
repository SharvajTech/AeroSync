package com.aerosync.propagation;

import com.aerosync.graph.DependencyRecord;
import com.aerosync.model.AircraftStatus;
import com.aerosync.model.DependencyType;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.propagation.PropagationPlanner.ConnectionRisk;
import com.aerosync.propagation.PropagationPlanner.Plan;
import com.aerosync.propagation.PropagationPlanner.PlannedFlight;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Generates resolution proposals for one airport affected by a shared
 * disruption, from the propagation plan (which already applies every accepted
 * decision) and what the airport can change itself.
 *
 * <p>Executable proposals (re-time, aircraft swap, connection hold) change the
 * flight records only when a controller applies them after accepting.
 * Advisory proposals (crew reserve, passenger rebooking, arrival planning)
 * describe work AeroSync cannot carry out because it holds no crew roster or
 * passenger records; accepting one records the decision and lets downstream
 * airports assume it.</p>
 */
public final class ProposalEngine {

    /** Disruption types where the aircraft itself is the problem or arrives late, so a swap can help. */
    static final Set<DisruptionType> AIRCRAFT_CAUSES = EnumSet.of(DisruptionType.AIRCRAFT_FAULT,
            DisruptionType.AIRCRAFT_UNAVAILABLE, DisruptionType.FLIGHT_DELAY, DisruptionType.CASCADING_DELAY,
            DisruptionType.TURNAROUND_CONFLICT);

    /** Smaller arrival delays are left to normal operations (no arrival plan is proposed). */
    static final int MIN_ARRIVAL_REPLAN_DELAY_MINUTES = 15;

    /** A summary of an accepted or executed upstream decision the proposals were based on. */
    public record UpstreamDecision(long proposalId, String airportCode, int hop, ProposalActionType actionType,
                                   String title, String status, String decidedBy, Instant decidedAt) {

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("proposal_id", proposalId);
            map.put("airport", airportCode);
            map.put("hop", hop);
            map.put("action_type", actionType.name());
            map.put("title", title);
            map.put("status", status);
            map.put("decided_by", decidedBy);
            map.put("decided_at", decidedAt == null ? null : decidedAt.toString());
            return map;
        }
    }

    /**
     * A partner for an aircraft swap at the same airport: a later departure whose aircraft could fly the
     * delayed flight instead.
     *
     * @param partnerAircraftAvailableAt when the partner's aircraft can leave on the delayed flight
     * @param evidence                   how its presence at the airport is known (null: not established)
     * @param availabilityDetail         that evidence in words
     * @param typeDetail                 why the aircraft types match
     */
    public record SwapCandidate(NetworkFlight partner, Instant partnerAircraftAvailableAt, int minimumTurnaroundMinutes,
                                SwapFeasibility.Evidence evidence, String availabilityDetail, String typeDetail) {

        public SwapCandidate(NetworkFlight partner, Instant partnerAircraftAvailableAt, int minimumTurnaroundMinutes) {
            this(partner, partnerAircraftAvailableAt, minimumTurnaroundMinutes, null, null, null);
        }
    }

    /** Remaining legs simulated for each swap candidate (both aircraft's rotations). */
    static final int SWAP_SIMULATION_DEPTH = PropagationSettings.MAX_SUPPORTED_DEPTH;

    /**
     * Finds later departures whose aircraft is demonstrably at the airport and may operate the flight
     * (see {@link JpaSwapCandidateFinder}).
     */
    @FunctionalInterface
    public interface SwapCandidateFinder {
        List<SwapCandidate> find(NetworkFlight flight, PropagationSettings settings);

        SwapCandidateFinder NONE = (flight, settings) -> List.of();
    }

    /**
     * @param network the operational network, to simulate the network-wide effect of an aircraft swap
     *                (null: no swap is proposed, because its effect cannot be checked)
     */
    public record ProposalContext(long disruptionId, DisruptionType disruptionType, String airportCode, int hop,
                                  Plan plan, DecisionEffects effects, List<UpstreamDecision> upstreamDecisions,
                                  Set<UUID> locallyDecidedFlights, Set<String> rejectedActionKeys,
                                  PropagationSettings settings, SwapCandidateFinder swaps, NetworkData network) {
    }

    public record ProposalDraft(ProposalActionType actionType, String actionKey, String title, String reason,
                                List<String> affectedFlightIds, Map<String, Object> expectedImpact,
                                List<String> tradeOffs, List<Map<String, Object>> constraints,
                                Map<String, Object> plannedChanges) {

        public boolean executable() {
            return actionType.executable();
        }
    }

    private ProposalEngine() {
    }

    public static List<ProposalDraft> generate(ProposalContext ctx) {
        Plan plan = ctx.plan();
        List<ProposalDraft> drafts = new ArrayList<>();
        DateTimeFormatter clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).withZone(ctx.settings().zone());

        for (PlannedFlight planned : plan.flights()) {
            NetworkFlight flight = planned.flight();
            if (!flight.origin().equals(ctx.airportCode()) || !flight.open() || planned.decided()
                    || ctx.locallyDecidedFlights().contains(flight.flightId())) {
                continue;
            }
            int delay = planned.expectedDelayMinutes();
            if (delay <= 0) {
                continue;
            }
            boolean root = planned.hop() == 0;
            boolean aircraftCause = root ? AIRCRAFT_CAUSES.contains(ctx.disruptionType())
                    : planned.delayCause() == DependencyType.AIRCRAFT_ROTATION;
            boolean crewCause = root ? ctx.disruptionType() == DisruptionType.CREW_TIMEOUT
                    : planned.delayCause() == DependencyType.CREW_ROTATION;

            if (delay > flight.delayMinutes()) {
                drafts.add(retime(ctx, planned, clock));
            }
            if (aircraftCause && flight.aircraftId() != null) {
                swap(ctx, planned, clock).ifPresent(drafts::add);
            }
            if (crewCause && !ctx.effects().crewArranged(flight.flightId())) {
                drafts.add(crew(ctx, planned));
            }
        }

        for (ConnectionRisk risk : plan.connectionRisks()) {
            Optional<PlannedFlight> connecting = plan.flight(risk.connectingFlightId());
            Optional<PlannedFlight> inbound = plan.flight(risk.inboundFlightId());
            if (connecting.isEmpty() || inbound.isEmpty()) {
                continue;
            }
            NetworkFlight flight = connecting.get().flight();
            if (!flight.origin().equals(ctx.airportCode()) || !flight.open() || connecting.get().decided()
                    || ctx.locallyDecidedFlights().contains(flight.flightId())
                    || flight.delayMinutes() >= risk.shortfallMinutes()) {
                continue;
            }
            if (risk.shortfallMinutes() <= ctx.settings().maxConnectionHoldMinutes()) {
                drafts.add(hold(ctx, risk, inbound.get(), connecting.get(), clock));
            }
            drafts.add(rebook(ctx, risk, inbound.get(), connecting.get()));
        }

        if (drafts.isEmpty()) {
            for (PlannedFlight planned : plan.flights()) {
                NetworkFlight flight = planned.flight();
                boolean arrivesHere = flight.destination().equals(ctx.airportCode())
                        && plan.airport(ctx.airportCode()).map(a -> a.arrivingFlightIds().contains(flight.flightId()))
                        .orElse(false);
                if (arrivesHere && planned.expectedDelayMinutes() >= MIN_ARRIVAL_REPLAN_DELAY_MINUTES
                        && !flight.cancelled()) {
                    drafts.add(arrival(ctx, planned, clock));
                }
            }
        }
        drafts.removeIf(d -> ctx.rejectedActionKeys().contains(d.actionKey()));
        return List.copyOf(drafts);
    }

    // ── Actions ─────────────────────────────────────────────────────────────

    private static ProposalDraft retime(ProposalContext ctx, PlannedFlight planned, DateTimeFormatter clock) {
        NetworkFlight flight = planned.flight();
        int delay = planned.expectedDelayMinutes();
        List<PlannedFlight> downstream = downstreamDelayed(ctx.plan(), flight.flightId());
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("flight_delay_minutes", delay);
        impact.put("new_departure", flight.expectedDeparture(delay).toString());
        impact.put("downstream_flights_delayed", downstream.size());
        impact.put("max_downstream_delay_minutes",
                downstream.stream().mapToInt(PlannedFlight::expectedDelayMinutes).max().orElse(0));
        List<String> tradeOffs = new ArrayList<>();
        tradeOffs.add("Passengers of " + flight.flightNumber() + " depart " + delay + " min late");
        if (!downstream.isEmpty()) {
            tradeOffs.add(downstream.size() + " connected flight(s) downstream still inherit a delay");
        }
        List<Map<String, Object>> constraints = new ArrayList<>();
        constraints.add(constraint("Schedule", "OK", "Departure moves from "
                + clock.format(flight.scheduledDeparture()) + " to " + clock.format(flight.expectedDeparture(delay))));
        constraints.add(cause(ctx, planned));
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("flight_id", flight.flightId().toString());
        change.put("flight_number", flight.flightNumber());
        change.put("delay_minutes", delay);
        change.put("previous_delay_minutes", flight.delayMinutes());
        change.put("flight_version", flight.version());
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("kind", "DELAY");
        changes.put("flights", List.of(change));
        return new ProposalDraft(ProposalActionType.DELAY_ADJUSTMENT,
                "RETIME:" + flight.flightId() + ":" + delay,
                "Re-time " + flight.flightNumber() + " to " + clock.format(flight.expectedDeparture(delay))
                        + " (+" + delay + " min)",
                why(ctx, planned) + " Re-timing makes the delay official so crews, gates and passengers plan with it.",
                List.of(flight.flightId().toString()), impact, tradeOffs, constraints, changes);
    }

    /** One swap candidate with its simulated network effect. */
    private record SwapOption(SwapCandidate candidate, int flightDelay, int partnerDelay,
                              PropagationPlanner.Simulation before, PropagationPlanner.Simulation after) {

        int networkChange() {
            return after.totalDelayMinutes() - before.totalDelayMinutes();
        }
    }

    /**
     * The best aircraft swap for a flight delayed by its aircraft, if one
     * reduces the delay of the network: both remaining rotations are simulated
     * ({@link PropagationPlanner#simulate}) with and without the swap, and a
     * swap that does not reduce the total delay of the flights it touches is
     * rejected, however much it helps the flight itself.
     */
    private static Optional<ProposalDraft> swap(ProposalContext ctx, PlannedFlight planned, DateTimeFormatter clock) {
        NetworkFlight flight = planned.flight();
        int delay = planned.expectedDelayMinutes();
        if (ctx.network() == null || flight.aircraftStatus() == AircraftStatus.RETIRED) {
            return Optional.empty();   // network effect unknowable / the aircraft cannot take over another flight
        }
        Instant aircraftReady = flight.expectedDeparture(delay);
        // Delay the swap cannot remove: other dependencies of the flight (crew, operational constraints).
        int otherConstraints = nonAircraftDelay(ctx, flight);
        Set<UUID> committed = committedToSwaps(ctx.effects());
        if (committed.contains(flight.flightId()) || committed.contains(flight.aircraftId())) {
            return Optional.empty();
        }
        SwapOption best = null;
        int candidates = 0;
        List<String> rejected = new ArrayList<>();
        for (SwapCandidate candidate : ctx.swaps().find(flight, ctx.settings())) {
            NetworkFlight partner = candidate.partner();
            if (partner.flightId().equals(flight.flightId()) || !partner.open()
                    || partner.aircraftId() == null || partner.aircraftId().equals(flight.aircraftId())
                    || committed.contains(partner.flightId()) || committed.contains(partner.aircraftId())
                    || ctx.plan().flight(partner.flightId()).map(p -> p.expectedDelayMinutes() > 0).orElse(false)) {
                continue;
            }
            candidates++;
            int flightDelay = (int) Math.max(otherConstraints,
                    Math.max(0, minutes(flight.scheduledDeparture(), candidate.partnerAircraftAvailableAt())));
            int partnerDelay = (int) Math.max(partner.delayMinutes(), minutes(partner.scheduledDeparture(),
                    aircraftReady.plus(Duration.ofMinutes(candidate.minimumTurnaroundMinutes()))));
            int partnerBefore = ctx.plan().flight(partner.flightId()).map(PlannedFlight::expectedDelayMinutes)
                    .orElse(partner.delayMinutes());
            PropagationPlanner.Simulation before = PropagationPlanner.simulate(
                    Map.of(flight.flightId(), delay, partner.flightId(), partnerBefore), SWAP_SIMULATION_DEPTH,
                    ctx.settings(), ctx.effects(), ctx.network(), Set.of());
            PropagationPlanner.Simulation after = PropagationPlanner.simulate(
                    Map.of(flight.flightId(), flightDelay, partner.flightId(), partnerDelay), SWAP_SIMULATION_DEPTH,
                    ctx.settings(), ctx.effects(), ctx.network(), Set.of());
            SwapOption option = new SwapOption(candidate, flightDelay, partnerDelay, before, after);
            if (before.truncated() || after.truncated()) {
                rejected.add(partner.flightNumber() + ": network effect not fully computable (flight cap reached)");
                continue;
            }
            if (option.networkChange() >= 0) {
                rejected.add(partner.flightNumber() + ": " + (option.networkChange() == 0 ? "does not reduce"
                        : "adds " + option.networkChange() + " min to") + " the network delay");
                continue;
            }
            if (best == null || compare(option, best) < 0) {
                best = option;
            }
        }
        if (best == null) {
            return Optional.empty();
        }
        SwapCandidate chosen = best.candidate();
        NetworkFlight partner = chosen.partner();
        int bestFlightDelay = best.flightDelay();
        int bestPartnerDelay = best.partnerDelay();
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("flight_delay_minutes_before", delay);
        impact.put("flight_delay_minutes_after", bestFlightDelay);
        impact.put("swap_flight_delay_minutes_after", bestPartnerDelay);
        impact.put("delay_minutes_saved", delay - bestFlightDelay - (bestPartnerDelay - partner.delayMinutes()));
        impact.put("network_delay_minutes_before", best.before().totalDelayMinutes());
        impact.put("network_delay_minutes_after", best.after().totalDelayMinutes());
        impact.put("network_delay_minutes_saved", -best.networkChange());
        impact.put("network_flights_delayed_before", best.before().delayedFlights());
        impact.put("network_flights_delayed_after", best.after().delayedFlights());
        impact.put("connections_at_risk_before", best.before().connectionRisks().size());
        impact.put("connections_at_risk_after", best.after().connectionRisks().size());
        impact.put("swap_candidates_evaluated", candidates);
        List<String> tradeOffs = new ArrayList<>();
        if (bestPartnerDelay > partner.delayMinutes()) {
            tradeOffs.add(partner.flightNumber() + " departs " + bestPartnerDelay + " min late with "
                    + flight.aircraftRegistration());
        }
        tradeOffs.add("The remaining rotations of " + flight.aircraftRegistration() + " and "
                + partner.aircraftRegistration() + " are exchanged");
        if (best.after().connectionRisks().size() > best.before().connectionRisks().size()) {
            tradeOffs.add((best.after().connectionRisks().size() - best.before().connectionRisks().size())
                    + " more passenger connection(s) at risk in the simulated network");
        }
        List<Map<String, Object>> constraints = new ArrayList<>();
        constraints.add(constraint("Aircraft type", "OK", chosen.typeDetail() != null ? chosen.typeDetail()
                : "Both are " + flight.aircraftType()));
        constraints.add(constraint("Operator", "OK", "Both aircraft are operated by "
                + (flight.aircraftAirline() == null ? flight.airline() : flight.aircraftAirline())));
        constraints.add(constraint("Aircraft status", "OK", partner.aircraftRegistration() + " is ACTIVE"));
        constraints.add(availabilityConstraint(chosen, ctx, clock));
        constraints.add(constraint("Turnaround", "OK", "Minimum " + chosen.minimumTurnaroundMinutes()
                + " min before " + flight.flightNumber() + " and before " + partner.flightNumber()));
        if (flight.aircraftStatus() != null && flight.aircraftStatus() != AircraftStatus.ACTIVE) {
            constraints.add(constraint("Return to service", "UNKNOWN", flight.aircraftRegistration() + " is "
                    + flight.aircraftStatus() + ": taking over " + partner.flightNumber() + " assumes it is ready at "
                    + clock.format(aircraftReady) + " (the reported delay); no maintenance release time is recorded"));
        }
        constraints.add(constraint("Network effect", "OK", "Simulated over both remaining rotations ("
                + SWAP_SIMULATION_DEPTH + " dependency hops): " + best.before().totalDelayMinutes() + " -> "
                + best.after().totalDelayMinutes() + " min of delay in total"));
        if (best.after().depthLimitReached()) {
            constraints.add(constraint("Later rotation", "UNKNOWN", "Flights beyond " + SWAP_SIMULATION_DEPTH
                    + " dependency hops are not simulated"));
        }
        constraints.add(constraint("Planned maintenance", "UNKNOWN", "No maintenance schedule is recorded; check "
                + partner.aircraftRegistration() + " has no check due during " + flight.flightNumber()
                + "'s rotation"));
        constraints.add(constraint("Cabin configuration", "UNKNOWN", "Seat capacity and cabin configuration are not "
                + "recorded; check " + partner.aircraftRegistration() + " can carry " + flight.flightNumber()
                + "'s bookings"));
        if (!rejected.isEmpty()) {
            constraints.add(constraint("Other candidates", "INFO", rejected.size() + " rejected: "
                    + String.join("; ", rejected.subList(0, Math.min(3, rejected.size())))
                    + (rejected.size() > 3 ? "; ..." : "")));
        }
        constraints.add(cause(ctx, planned));
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("kind", "AIRCRAFT_SWAP");
        changes.put("flight_id", flight.flightId().toString());
        changes.put("flight_number", flight.flightNumber());
        changes.put("swap_flight_id", partner.flightId().toString());
        changes.put("swap_flight_number", partner.flightNumber());
        changes.put("aircraft_id_from", flight.aircraftId().toString());
        changes.put("registration_from", flight.aircraftRegistration());
        changes.put("aircraft_id_to", partner.aircraftId().toString());
        changes.put("registration_to", partner.aircraftRegistration());
        changes.put("flight_delay_after", bestFlightDelay);
        changes.put("swap_flight_delay_after", bestPartnerDelay);
        changes.put("flight_version", flight.version());
        changes.put("swap_flight_version", partner.version());
        changes.put("partner_available_at", chosen.partnerAircraftAvailableAt().toString());
        changes.put("partner_turnaround_minutes", chosen.minimumTurnaroundMinutes());
        changes.put("partner_availability_evidence", chosen.evidence() == null ? null : chosen.evidence().name());
        changes.put("network_delay_minutes_before", best.before().totalDelayMinutes());
        changes.put("network_delay_minutes_after", best.after().totalDelayMinutes());
        return Optional.of(new ProposalDraft(ProposalActionType.AIRCRAFT_SWAP,
                "SWAP:" + flight.flightId() + ":" + partner.flightId(),
                "Swap " + flight.aircraftRegistration() + " on " + flight.flightNumber() + " with "
                        + partner.aircraftRegistration() + " from " + partner.flightNumber(),
                why(ctx, planned) + " " + partner.aircraftRegistration() + " (" + partner.aircraftType()
                        + ") can be ready at " + ctx.airportCode() + " and next flies " + partner.flightNumber()
                        + " at " + clock.format(partner.scheduledDeparture()) + ". With the swap "
                        + flight.flightNumber() + (bestFlightDelay == 0 ? " leaves on time" : " leaves "
                        + bestFlightDelay + " min late") + " and " + flight.aircraftRegistration() + " takes over "
                        + partner.flightNumber() + " once ready at " + clock.format(aircraftReady) + "; the "
                        + "simulated network delay falls from " + best.before().totalDelayMinutes() + " to "
                        + best.after().totalDelayMinutes() + " min.",
                List.of(flight.flightId().toString(), partner.flightId().toString()),
                impact, tradeOffs, constraints, changes));
    }

    /** Smaller network delay first, then the smaller worst delay, then the earlier partner departure. */
    private static int compare(SwapOption a, SwapOption b) {
        int byNetwork = Integer.compare(a.after().totalDelayMinutes() - a.before().totalDelayMinutes(),
                b.after().totalDelayMinutes() - b.before().totalDelayMinutes());
        if (byNetwork != 0) {
            return byNetwork;
        }
        int byMax = Integer.compare(a.after().maxDelayMinutes(), b.after().maxDelayMinutes());
        if (byMax != 0) {
            return byMax;
        }
        return a.candidate().partner().scheduledDeparture().compareTo(b.candidate().partner().scheduledDeparture());
    }

    private static Map<String, Object> availabilityConstraint(SwapCandidate candidate, ProposalContext ctx,
                                                              DateTimeFormatter clock) {
        String when = " from " + clock.format(candidate.partnerAircraftAvailableAt());
        if (candidate.evidence() == null) {
            return constraint("Availability", "UNKNOWN", candidate.partner().aircraftRegistration()
                    + " assumed at " + ctx.airportCode() + when + "; how this is known was not reported");
        }
        return switch (candidate.evidence()) {
            case ARRIVED -> constraint("Availability", "OK", candidate.availabilityDetail() + "; ready" + when);
            case EXPECTED -> constraint("Availability", "ESTIMATE", candidate.availabilityDetail() + "; ready" + when
                    + " if it arrives as expected (re-checked when the swap is applied)");
            case AIRCRAFT_RECORD -> constraint("Availability", "UNKNOWN", candidate.availabilityDetail());
        };
    }

    /** The delay a flight keeps whichever aircraft flies it: its crew and operational-constraint dependencies. */
    private static int nonAircraftDelay(ProposalContext ctx, NetworkFlight flight) {
        int delay = 0;
        for (DependencyRecord edge : ctx.plan().edges()) {
            if (!edge.targetFlightId().equals(flight.flightId())
                    || edge.type() == DependencyType.AIRCRAFT_ROTATION
                    || edge.type() == DependencyType.PASSENGER_CONNECTION
                    || (edge.type() == DependencyType.CREW_ROTATION && ctx.effects().crewArranged(flight.flightId()))) {
                continue;
            }
            Optional<PlannedFlight> source = ctx.plan().flight(edge.sourceFlightId());
            if (source.isEmpty()) {
                continue;
            }
            int slack = PropagationPlanner.slackMinutes(edge, source.get().flight(), flight, ctx.settings());
            int shortfall = Math.max(0, source.get().expectedDelayMinutes() - slack);
            delay = Math.max(delay, edge.type() == DependencyType.OPERATIONAL_CONSTRAINT
                    ? (int) Math.round(shortfall * Math.max(0.0, Math.min(1.0, edge.impactWeight()))) : shortfall);
        }
        return delay;
    }

    /** Flights and aircraft already part of an accepted (not yet applied) swap: not offered again. */
    private static Set<UUID> committedToSwaps(DecisionEffects effects) {
        Set<UUID> ids = new HashSet<>();
        for (ResolutionProposal proposal : effects.inEffect()) {
            Map<String, Object> changes = proposal.getPlannedChanges();
            if (proposal.getStatus() != ProposalStatus.ACCEPTED || changes == null
                    || !"AIRCRAFT_SWAP".equals(String.valueOf(changes.get("kind")))) {
                continue;
            }
            for (String key : List.of("flight_id", "swap_flight_id", "aircraft_id_from", "aircraft_id_to")) {
                Object value = changes.get(key);
                if (value != null) {
                    try {
                        ids.add(UUID.fromString(value.toString()));
                    } catch (IllegalArgumentException ignored) {
                        // not an id: nothing to exclude
                    }
                }
            }
        }
        return ids;
    }

    private static ProposalDraft crew(ProposalContext ctx, PlannedFlight planned) {
        NetworkFlight flight = planned.flight();
        int delay = planned.expectedDelayMinutes();
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("delay_avoided_minutes", delay);
        impact.put("downstream_flights_protected", downstreamDelayed(ctx.plan(), flight.flightId()).size());
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("kind", "CREW_RESERVE");
        changes.put("flight_id", flight.flightId().toString());
        changes.put("flight_number", flight.flightNumber());
        return new ProposalDraft(ProposalActionType.CREW_REALLOCATION, "CREW:" + flight.flightId(),
                "Arrange a reserve crew for " + flight.flightNumber(),
                why(ctx, planned) + " A reserve crew would let " + flight.flightNumber() + " leave on time.",
                List.of(flight.flightId().toString()), impact,
                List.of("Uses a reserve crew at " + ctx.airportCode()),
                List.of(constraint("Crew roster", "NOT_AVAILABLE", "AeroSync holds no crew roster: arrange the crew "
                        + "outside AeroSync; accepting records the decision for downstream airports"), cause(ctx, planned)),
                changes);
    }

    private static ProposalDraft hold(ProposalContext ctx, ConnectionRisk risk, PlannedFlight inbound,
                                      PlannedFlight connecting, DateTimeFormatter clock) {
        NetworkFlight flight = connecting.flight();
        int hold = risk.shortfallMinutes();
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("connection_protected", true);
        impact.put("connecting_passengers", risk.passengers());
        impact.put("flight_delay_minutes", hold);
        impact.put("downstream_flights_delayed", downstreamDelayed(ctx.plan(), flight.flightId()).size());
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("flight_id", flight.flightId().toString());
        change.put("flight_number", flight.flightNumber());
        change.put("delay_minutes", hold);
        change.put("previous_delay_minutes", flight.delayMinutes());
        change.put("flight_version", flight.version());
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("kind", "DELAY");
        changes.put("inbound_flight_id", inbound.flightId().toString());
        changes.put("flights", List.of(change));
        return new ProposalDraft(ProposalActionType.CONNECTION_HOLD,
                "HOLD:" + inbound.flightId() + ":" + flight.flightId() + ":" + hold,
                "Hold " + flight.flightNumber() + " " + hold + " min for connecting passengers from "
                        + inbound.flight().flightNumber(),
                inbound.flight().flightNumber() + " arrives " + inbound.expectedDelayMinutes() + " min late; its "
                        + passengers(risk) + " connecting to " + flight.flightNumber() + " would be " + hold
                        + " min short of the " + risk.minimumConnectionMinutes() + " min connection time.",
                List.of(flight.flightId().toString(), inbound.flightId().toString()), impact,
                List.of("Other passengers of " + flight.flightNumber() + " depart " + hold + " min late ("
                        + clock.format(flight.expectedDeparture(hold)) + ")"),
                List.of(constraint("Maximum hold", "OK", hold + " min is within the "
                        + ctx.settings().maxConnectionHoldMinutes() + " min limit"),
                        constraint("Passenger count", risk.passengers() == null ? "UNKNOWN" : "ESTIMATE",
                                risk.passengers() == null ? "Not recorded for this connection"
                                        : "Estimate from the connection record, not a booking list")),
                changes);
    }

    private static ProposalDraft rebook(ProposalContext ctx, ConnectionRisk risk, PlannedFlight inbound,
                                        PlannedFlight connecting) {
        NetworkFlight flight = connecting.flight();
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("connecting_passengers", risk.passengers());
        impact.put("flight_delay_minutes", 0);
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("kind", "REBOOKING");
        changes.put("inbound_flight_id", inbound.flightId().toString());
        changes.put("connecting_flight_id", flight.flightId().toString());
        changes.put("passengers", risk.passengers());
        return new ProposalDraft(ProposalActionType.PASSENGER_REBOOKING,
                "REBOOK:" + inbound.flightId() + ":" + flight.flightId(),
                "Rebook " + passengers(risk) + " from " + inbound.flight().flightNumber() + " off "
                        + flight.flightNumber(),
                "The connection from " + inbound.flight().flightNumber() + " to " + flight.flightNumber() + " is "
                        + risk.shortfallMinutes() + " min short; " + flight.flightNumber() + " can leave on time if "
                        + "the connecting passengers are rebooked.",
                List.of(flight.flightId().toString(), inbound.flightId().toString()), impact,
                List.of("Connecting passengers reach their destination later"),
                List.of(constraint("Passenger records", "NOT_AVAILABLE", "AeroSync holds no bookings: rebook "
                        + "outside AeroSync; accepting records the decision")),
                changes);
    }

    private static ProposalDraft arrival(ProposalContext ctx, PlannedFlight planned, DateTimeFormatter clock) {
        NetworkFlight flight = planned.flight();
        int delay = planned.expectedDelayMinutes();
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("arrival_delay_minutes", delay);
        impact.put("expected_arrival", flight.expectedArrival(delay).toString());
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("kind", "ARRIVAL_PLAN");
        changes.put("flight_id", flight.flightId().toString());
        changes.put("flight_number", flight.flightNumber());
        changes.put("expected_arrival", flight.expectedArrival(delay).toString());
        return new ProposalDraft(ProposalActionType.ARRIVAL_REPLAN, "ARRIVAL:" + flight.flightId() + ":" + delay,
                "Plan for " + flight.flightNumber() + " arriving " + delay + " min late ("
                        + clock.format(flight.expectedArrival(delay)) + ")",
                flight.flightNumber() + " from " + flight.origin() + " is expected " + delay + " min late at "
                        + ctx.airportCode() + ". No departure here depends on it in the recorded network; stand "
                        + "and ground handling need the new time.",
                List.of(flight.flightId().toString()), impact,
                List.of("Stand and ground-handling plans change"),
                List.of(constraint("Gate data", "NOT_AVAILABLE", "No gate is recorded for network flights; plan the "
                        + "stand outside AeroSync")),
                changes);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private static String why(ProposalContext ctx, PlannedFlight planned) {
        NetworkFlight flight = planned.flight();
        String text;
        if (planned.hop() == 0) {
            text = flight.flightNumber() + " is disrupted (" + label(ctx.disruptionType().name()) + "); expected delay "
                    + planned.expectedDelayMinutes() + " min.";
        } else {
            NetworkFlight parent = ctx.plan().flight(planned.parentFlightId()).map(PlannedFlight::flight).orElse(null);
            String via = planned.delayCause() == null ? "a connection" : switch (planned.delayCause()) {
                case AIRCRAFT_ROTATION -> "its aircraft";
                case CREW_ROTATION -> "its crew";
                case PASSENGER_CONNECTION -> "connecting passengers";
                case OPERATIONAL_CONSTRAINT -> "an operational constraint";
            };
            text = flight.flightNumber() + " waits for " + via + (parent == null ? "" : " from " + parent.flightNumber())
                    + " (hop " + planned.hop() + ")"
                    + (planned.slackMinutes() == null ? "" : "; " + planned.slackMinutes() + " min of slack")
                    + " leaves " + planned.expectedDelayMinutes() + " min of delay.";
        }
        if (!ctx.upstreamDecisions().isEmpty()) {
            text += " Takes into account " + ctx.upstreamDecisions().size() + " upstream decision(s).";
        }
        return text;
    }

    private static Map<String, Object> cause(ProposalContext ctx, PlannedFlight planned) {
        if (planned.hop() == 0) {
            return constraint("Delay cause", "INFO", label(ctx.disruptionType().name()) + " at " + ctx.airportCode());
        }
        // The strongest constraint can come from a flight at any hop (not necessarily the previous one).
        Optional<PlannedFlight> parent = planned.parentFlightId() == null ? Optional.empty()
                : ctx.plan().flight(planned.parentFlightId());
        return constraint("Delay cause", "INFO", (planned.delayCause() == null ? "Connection"
                : label(planned.delayCause().name()))
                + parent.map(p -> " from " + p.flight().flightNumber() + " (hop " + p.hop() + ")").orElse(""));
    }

    private static List<PlannedFlight> downstreamDelayed(Plan plan, UUID flightId) {
        return plan.flights().stream()
                .filter(f -> !f.flightId().equals(flightId) && f.path().contains(flightId) && f.expectedDelayMinutes() > 0)
                .toList();
    }

    private static Map<String, Object> constraint(String name, String status, String detail) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", name);
        map.put("status", status);
        map.put("detail", detail);
        return map;
    }

    private static String passengers(ConnectionRisk risk) {
        return risk.passengers() == null ? "connecting passengers" : risk.passengers() + " connecting passengers";
    }

    private static long minutes(Instant from, Instant to) {
        return Duration.between(from, to).toMinutes();
    }

    static String label(String enumName) {
        String text = enumName.toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
}
