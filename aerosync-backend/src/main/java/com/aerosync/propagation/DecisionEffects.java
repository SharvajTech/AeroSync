package com.aerosync.propagation;

import com.aerosync.model.ProposalActionType;
import com.aerosync.model.ResolutionProposal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Operational assumptions created by accepted or executed proposals: the
 * delay a decision fixed for a flight, crews arranged outside AeroSync, and
 * connections handled by a hold or rebooking. Propagation and proposal
 * generation apply them, so downstream airports work from the decided state.
 */
public final class DecisionEffects {

    private final Map<UUID, Integer> delayOverrides;
    private final Set<UUID> crewArranged;
    private final Set<String> connectionsHandled;
    private final List<ResolutionProposal> inEffect;

    private DecisionEffects(Map<UUID, Integer> delayOverrides, Set<UUID> crewArranged,
                            Set<String> connectionsHandled, List<ResolutionProposal> inEffect) {
        this.delayOverrides = Map.copyOf(delayOverrides);
        this.crewArranged = Set.copyOf(crewArranged);
        this.connectionsHandled = Set.copyOf(connectionsHandled);
        this.inEffect = List.copyOf(inEffect);
    }

    public static DecisionEffects none() {
        return new DecisionEffects(Map.of(), Set.of(), Set.of(), List.of());
    }

    /** Effects of the given proposals that are accepted or executed (others are ignored), oldest decision first. */
    public static DecisionEffects from(Collection<ResolutionProposal> proposals) {
        List<ResolutionProposal> active = new ArrayList<>();
        for (ResolutionProposal proposal : proposals) {
            if (proposal.isInEffect()) {
                active.add(proposal);
            }
        }
        active.sort(Comparator.comparing((ResolutionProposal p) -> p.getDecidedAt() == null ? java.time.Instant.EPOCH
                : p.getDecidedAt()).thenComparing(ResolutionProposal::getId, Comparator.nullsLast(Comparator.naturalOrder())));
        Map<UUID, Integer> delays = new HashMap<>();
        Set<UUID> crews = new HashSet<>();
        Set<String> connections = new HashSet<>();
        for (ResolutionProposal proposal : active) {
            Map<String, Object> changes = proposal.getPlannedChanges();
            if (changes == null) {
                continue;
            }
            switch (String.valueOf(changes.get("kind"))) {
                case "DELAY" -> {
                    for (Map<String, Object> flight : PlannedChanges.list(changes, "flights")) {
                        delays.put(PlannedChanges.uuid(flight, "flight_id"), PlannedChanges.integer(flight, "delay_minutes"));
                    }
                    Object inbound = changes.get("inbound_flight_id");
                    if (inbound != null && proposal.getActionType() == ProposalActionType.CONNECTION_HOLD) {
                        for (Map<String, Object> flight : PlannedChanges.list(changes, "flights")) {
                            connections.add(inbound + ">" + flight.get("flight_id"));
                        }
                    }
                }
                case "AIRCRAFT_SWAP" -> {
                    delays.put(PlannedChanges.uuid(changes, "flight_id"), PlannedChanges.integer(changes, "flight_delay_after"));
                    delays.put(PlannedChanges.uuid(changes, "swap_flight_id"),
                            PlannedChanges.integer(changes, "swap_flight_delay_after"));
                }
                case "CREW_RESERVE" -> crews.add(PlannedChanges.uuid(changes, "flight_id"));
                case "REBOOKING" -> connections.add(changes.get("inbound_flight_id") + ">" + changes.get("connecting_flight_id"));
                default -> {
                    // ARRIVAL_PLAN and unknown kinds change no assumption.
                }
            }
        }
        return new DecisionEffects(delays, crews, connections, active);
    }

    public Optional<Integer> delayOverride(UUID flightId) {
        return Optional.ofNullable(delayOverrides.get(flightId));
    }

    public boolean crewArranged(UUID flightId) {
        return crewArranged.contains(flightId);
    }

    public boolean connectionHandled(UUID inboundFlightId, UUID connectingFlightId) {
        return connectionsHandled.contains(inboundFlightId + ">" + connectingFlightId);
    }

    /** Accepted or executed proposals, oldest decision first. */
    public List<ResolutionProposal> inEffect() {
        return inEffect;
    }
}
