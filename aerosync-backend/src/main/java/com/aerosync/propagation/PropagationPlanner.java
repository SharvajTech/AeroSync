package com.aerosync.propagation;

import com.aerosync.graph.DependencyRecord;
import com.aerosync.graph.DependencyTraversal;
import com.aerosync.model.DependencyType;
import com.aerosync.model.DisruptionAirport.Involvement;
import com.aerosync.model.FlightInstanceStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;

/**
 * Plans how a disruption of one flight propagates through the connected-flight
 * graph, up to {@link PropagationSettings#maxDepth()} dependency hops.
 *
 * <p>Only recorded, active dependencies are followed, downstream (from the
 * flight that is late to the flight that waits for it). For every dependency
 * the delay that can pass on is
 * {@code max(0, incoming delay − available slack)}, where the slack is the
 * scheduled gap minus the dependency's minimum connection (or the configured
 * default), and then, by type:</p>
 * <ul>
 *   <li>{@code AIRCRAFT_ROTATION}: the next flight cannot leave before its
 *       aircraft is there: it inherits the whole shortfall.</li>
 *   <li>{@code CREW_ROTATION}: the same for the crew, unless an accepted
 *       decision arranged a reserve crew (then nothing passes on).</li>
 *   <li>{@code PASSENGER_CONNECTION}: the connecting flight does not wait by
 *       itself: no delay passes on; passengers are at risk when the shortfall
 *       is positive (a connection risk, handled by hold or rebooking
 *       proposals).</li>
 *   <li>{@code OPERATIONAL_CONSTRAINT}: a shared resource (for example a ground
 *       handling team) that can be partly worked around: the flight inherits
 *       {@code impact_weight} (0..1) of the shortfall. The impact weight never
 *       scales the other types; for them it only ranks paths.</li>
 * </ul>
 * <p>A flight with several incoming dependencies gets the <b>largest</b>
 * delay any of them imposes (the strongest constraint), whichever path
 * reached it first: all dependencies among the reached flights are evaluated,
 * in dependency order (each flight after every flight it depends on), not
 * only those the breadth-first search happened to follow. A recorded delay
 * larger than the induced one is kept. Cancelled or diverted flights and
 * flights that already left carry no delay onwards. Accepted decisions
 * ({@link DecisionEffects}) override computed delays.</p>
 * <p>The hop of a flight is its shortest dependency distance from the
 * disrupted flight (hop 0); flights further than the maximum depth are not
 * propagated. Its departure airport is involved at that hop, its arrival
 * airport at the next hop when that is still within the limit (BOM→BLR at
 * hop 0 involves BLR at hop 1; BLR→DEL at hop 1 involves DEL at hop 2;
 * nothing at hop 3). A dependency loop (bad data: a flight that would wait
 * for itself) cannot make the evaluation loop: the dependency closing it is
 * ignored and noted.</p>
 */
public final class PropagationPlanner {

    /**
     * A flight reached by the disruption.
     *
     * @param hop            shortest dependency distance from the disrupted flight
     * @param parentFlightId the flight whose dependency imposes the expected delay (the strongest constraint;
     *                       when nothing passes on, the tightest one)
     * @param via            that dependency
     * @param path           flights from the disrupted flight along those strongest dependencies
     * @param slackMinutes   slack of that dependency
     * @param delayCause     type of that dependency
     */
    public record PlannedFlight(NetworkFlight flight, int hop, UUID parentFlightId, DependencyRecord via,
                                List<UUID> path, double pathImpactWeight, Integer slackMinutes,
                                int expectedDelayMinutes, DependencyType delayCause, boolean decided,
                                String note) {

        public UUID flightId() {
            return flight.flightId();
        }
    }

    /** Passengers of an inbound flight who will miss a connection. */
    public record ConnectionRisk(UUID dependencyId, UUID inboundFlightId, UUID connectingFlightId,
                                 int shortfallMinutes, Integer passengers, int minimumConnectionMinutes) {
    }

    /** An airport involved in the disruption. */
    public record AirportImpact(String airportCode, int hop, Involvement involvement,
                                List<UUID> departingFlightIds, List<UUID> arrivingFlightIds,
                                int maxExpectedDelayMinutes) {

        public int affectedFlights() {
            Set<UUID> all = new LinkedHashSet<>(departingFlightIds);
            all.addAll(arrivingFlightIds);
            return all.size();
        }
    }

    public record Plan(UUID rootFlightId, int maxDepth, List<PlannedFlight> flights, List<DependencyRecord> edges,
                       List<ConnectionRisk> connectionRisks, List<AirportImpact> airports,
                       boolean depthLimitReached, boolean truncated, List<String> notes) {

        public Optional<PlannedFlight> flight(UUID flightId) {
            return flights.stream().filter(f -> f.flightId().equals(flightId)).findFirst();
        }

        public Optional<AirportImpact> airport(String code) {
            return airports.stream().filter(a -> a.airportCode().equals(code)).findFirst();
        }

        public PlannedFlight root() {
            return flights.get(0);
        }

        public List<PlannedFlight> children(UUID flightId) {
            return flights.stream().filter(f -> flightId.equals(f.parentFlightId())).toList();
        }
    }

    /**
     * What-if result of {@link #simulate}: the delay of every flight reached
     * from the seed flights, with the same rules as a plan.
     */
    public record Simulation(Map<UUID, Integer> delays, List<ConnectionRisk> connectionRisks, boolean truncated,
                             boolean depthLimitReached, List<String> notes) {

        /** Sum of the expected delays of every flight in the simulation (seeds included). */
        public int totalDelayMinutes() {
            return delays.values().stream().mapToInt(Integer::intValue).sum();
        }

        public int delayedFlights() {
            return (int) delays.values().stream().filter(d -> d > 0).count();
        }

        public int maxDelayMinutes() {
            return delays.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        }

        public int delayOf(UUID flightId) {
            return delays.getOrDefault(flightId, 0);
        }
    }

    /** A flight whose delay is given, not computed (the disrupted flight, or a what-if assumption). */
    private record Seed(int delayMinutes, boolean decided, String note) {
    }

    /** How one flight's delay was determined. */
    private record Evaluated(int expectedDelayMinutes, DependencyRecord via, Integer slackMinutes,
                             DependencyType cause, boolean decided, String note) {
    }

    /**
     * @param hops        shortest dependency distance from a seed, through loaded flights only
     * @param unreachable loaded flights only reachable through a flight that could not be loaded
     * @param beyondDepth loaded flights only reachable beyond the maximum depth that way
     */
    private record Evaluation(Map<UUID, Evaluated> results, List<UUID> order, Map<UUID, Integer> hops,
                              List<ConnectionRisk> risks, Set<UUID> unreachable, Set<UUID> beyondDepth,
                              List<String> notes) {
    }

    private PropagationPlanner() {
    }

    public static Plan plan(NetworkFlight root, int disruptionDelayMinutes, PropagationSettings settings,
                            DecisionEffects effects, NetworkData data) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(data, "data");
        effects = effects == null ? DecisionEffects.none() : effects;
        List<String> notes = new ArrayList<>();

        List<DependencyTraversal.Reach> reached = List.of();
        boolean depthLimitReached = false;
        boolean truncated = false;
        if (settings.maxDepth() > 0) {
            DependencyTraversal.Result result = DependencyTraversal.traverse(root.flightId(), root.scheduledDeparture(),
                    DependencyTraversal.Direction.DOWNSTREAM,
                    new DependencyTraversal.Options(settings.maxDepth(), null, 0.0, settings.horizon(),
                            settings.maxFlights()),
                    (direction, frontier) -> data.outgoing(frontier));
            reached = result.reached();
            depthLimitReached = result.depthLimitReached();
            truncated = result.truncated();
        } else {
            depthLimitReached = !data.outgoing(List.of(root.flightId())).isEmpty();
        }

        Map<UUID, Integer> hops = new LinkedHashMap<>();
        hops.put(root.flightId(), 0);
        reached.forEach(r -> hops.putIfAbsent(r.flightId(), r.depth()));
        Map<UUID, NetworkFlight> flights = new HashMap<>(data.flights(hops.keySet()));
        flights.put(root.flightId(), root);
        Set<UUID> missing = new LinkedHashSet<>(hops.keySet());
        missing.removeAll(flights.keySet());

        // Every dependency among the reached flights, not only those the traversal followed.
        List<DependencyRecord> edges = internalEdges(data, flights.keySet(), Set.of(root.flightId()), notes);

        Optional<Integer> rootOverride = effects.delayOverride(root.flightId());
        int rootDelay = rootOverride.orElse(Math.max(disruptionDelayMinutes, root.delayMinutes()));
        String rootNote = null;
        if (root.cancelled()) {
            rootDelay = 0;
            rootNote = (root.status() == FlightInstanceStatus.DIVERTED ? "Diverted" : "Cancelled")
                    + ": carries no delay onwards";
        } else if (rootOverride.isPresent()) {
            rootNote = "Delay set by an accepted decision";
        }
        Map<UUID, Seed> seeds = Map.of(root.flightId(), new Seed(rootDelay, rootOverride.isPresent(), rootNote));
        Evaluation evaluation = evaluate(seeds, flights, edges, settings.maxDepth(), settings, effects);
        notes.addAll(evaluation.notes());
        depthLimitReached = depthLimitReached || !evaluation.beyondDepth().isEmpty();

        // Planned flights, in dependency order (paths need their parent first), then sorted for output.
        Map<UUID, List<UUID>> paths = new HashMap<>();
        Map<UUID, Double> weights = new HashMap<>();
        List<PlannedFlight> planned = new ArrayList<>();
        for (UUID id : evaluation.order()) {
            Evaluated result = evaluation.results().get(id);
            NetworkFlight flight = flights.get(id);
            List<UUID> path;
            double weight;
            UUID parent = null;
            if (result.via() == null) {
                path = List.of(id);
                weight = 1.0;
            } else {
                parent = result.via().sourceFlightId();
                List<UUID> chain = new ArrayList<>(paths.get(parent));
                chain.add(id);
                path = List.copyOf(chain);
                weight = weights.get(parent) * result.via().impactWeight();
            }
            paths.put(id, path);
            weights.put(id, weight);
            planned.add(new PlannedFlight(flight, evaluation.hops().get(id), parent, result.via(), path, weight,
                    result.slackMinutes(), result.expectedDelayMinutes(), result.cause(), result.decided(),
                    result.note()));
        }
        planned.sort(Comparator.comparingInt(PlannedFlight::hop)
                .thenComparing(f -> f.flight().scheduledDeparture())
                .thenComparing(f -> f.flight().flightNumber())
                .thenComparing(PlannedFlight::flightId));

        int lost = missing.size() + evaluation.unreachable().size();
        if (lost > 0) {
            notes.add(lost + " connected flight(s) could not be loaded or are only reachable through one that "
                    + "could not; the propagation stops there");
        }
        if (truncated) {
            notes.add("Stopped at " + settings.maxFlights() + " flights");
        }
        if (depthLimitReached) {
            notes.add("Further connected flights exist beyond the maximum depth of " + settings.maxDepth()
                    + " and are not propagated");
        }
        Set<UUID> plannedIds = new HashSet<>(evaluation.order());
        List<DependencyRecord> keptEdges = edges.stream()
                .filter(e -> plannedIds.contains(e.sourceFlightId()) && plannedIds.contains(e.targetFlightId()))
                .toList();
        return new Plan(root.flightId(), settings.maxDepth(), List.copyOf(planned), keptEdges,
                List.copyOf(evaluation.risks()), airports(planned, settings.maxDepth()), depthLimitReached, truncated,
                List.copyOf(notes));
    }

    /**
     * What-if evaluation with the same rules as {@link #plan}: the seed
     * flights get the given delays, and every flight reachable from them
     * within {@code maxDepth} dependencies and the settings' horizon gets the
     * delay its dependencies impose. Dependencies in {@code excludedDependencyIds}
     * are treated as removed (for example rotations a swap would re-wire).
     */
    public static Simulation simulate(Map<UUID, Integer> seedDelays, int maxDepth, PropagationSettings settings,
                                      DecisionEffects effects, NetworkData data, Set<UUID> excludedDependencyIds) {
        Objects.requireNonNull(seedDelays, "seedDelays");
        effects = effects == null ? DecisionEffects.none() : effects;
        Set<UUID> excluded = excludedDependencyIds == null ? Set.of() : excludedDependencyIds;
        List<String> notes = new ArrayList<>();
        Map<UUID, NetworkFlight> seedsLoaded = data.flights(seedDelays.keySet());
        Instant earliest = seedsLoaded.values().stream().map(NetworkFlight::scheduledDeparture)
                .min(Comparator.naturalOrder()).orElse(null);

        // Multi-source breadth-first reachability (shortest hop from any seed).
        Map<UUID, Integer> hops = new LinkedHashMap<>();
        seedDelays.keySet().forEach(id -> hops.put(id, 0));
        Set<UUID> frontier = new LinkedHashSet<>(seedDelays.keySet());
        boolean truncated = false;
        boolean depthLimitReached = false;
        int depth = 0;
        while (!frontier.isEmpty() && !truncated) {
            List<DependencyRecord> out = data.outgoing(frontier).stream()
                    .filter(e -> e.active() && !excluded.contains(e.dependencyId()))
                    .filter(e -> earliest == null || e.targetScheduledDeparture() == null
                            || !e.targetScheduledDeparture().isAfter(earliest.plus(settings.horizon())))
                    .toList();
            if (depth >= maxDepth) {
                depthLimitReached = out.stream().anyMatch(e -> !hops.containsKey(e.targetFlightId()));
                break;
            }
            depth++;
            Set<UUID> next = new LinkedHashSet<>();
            for (DependencyRecord edge : out) {
                if (hops.containsKey(edge.targetFlightId())) {
                    continue;
                }
                if (hops.size() >= settings.maxFlights() + seedDelays.size()) {
                    truncated = true;
                    break;
                }
                hops.put(edge.targetFlightId(), depth);
                next.add(edge.targetFlightId());
            }
            frontier = next;
        }
        Map<UUID, NetworkFlight> flights = new HashMap<>(data.flights(hops.keySet()));
        List<DependencyRecord> edges = internalEdges(data, flights.keySet(), seedDelays.keySet(), notes).stream()
                .filter(e -> !excluded.contains(e.dependencyId()))
                .toList();
        Map<UUID, Seed> seeds = new LinkedHashMap<>();
        seedDelays.forEach((id, delay) -> seeds.put(id, new Seed(Math.max(0, delay), true, null)));
        seeds.keySet().removeIf(id -> !flights.containsKey(id));
        Evaluation evaluation = evaluate(seeds, flights, edges, maxDepth, settings, effects);
        notes.addAll(evaluation.notes());
        depthLimitReached = depthLimitReached || !evaluation.beyondDepth().isEmpty();
        Map<UUID, Integer> delays = new LinkedHashMap<>();
        for (UUID id : evaluation.order()) {
            delays.put(id, evaluation.results().get(id).expectedDelayMinutes());
        }
        if (truncated) {
            notes.add("Stopped at " + settings.maxFlights() + " flights");
        }
        return new Simulation(Collections.unmodifiableMap(delays), List.copyOf(evaluation.risks()), truncated,
                depthLimitReached, List.copyOf(notes));
    }

    // ── Core: delays of a reached set in dependency order ─────────────────────

    /**
     * Active dependencies among the given flights. Dependencies into a seed
     * (the disrupted flight) are ignored: its delay is given.
     */
    private static List<DependencyRecord> internalEdges(NetworkData data, Set<UUID> flightIds, Set<UUID> seeds,
                                                        List<String> notes) {
        if (flightIds.isEmpty()) {
            return List.of();
        }
        List<DependencyRecord> edges = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        int intoSeeds = 0;
        for (DependencyRecord edge : data.outgoing(flightIds)) {
            if (!edge.active() || !flightIds.contains(edge.targetFlightId())
                    || edge.sourceFlightId().equals(edge.targetFlightId()) || !seen.add(edge.dependencyId())) {
                continue;
            }
            if (seeds.contains(edge.targetFlightId())) {
                intoSeeds++;
                continue;
            }
            edges.add(edge);
        }
        if (intoSeeds > 0) {
            notes.add(intoSeeds + " dependency(ies) from propagated flights back into the disrupted flight were "
                    + "ignored (dependency loop in the data)");
        }
        edges.sort(Comparator.comparing(DependencyRecord::dependencyId));
        return edges;
    }

    private static Evaluation evaluate(Map<UUID, Seed> seeds, Map<UUID, NetworkFlight> flights,
                                       List<DependencyRecord> edges, int maxDepth,
                                       PropagationSettings settings, DecisionEffects effects) {
        List<String> notes = new ArrayList<>();
        Map<UUID, List<DependencyRecord>> incoming = new HashMap<>();
        Map<UUID, List<DependencyRecord>> outgoing = new HashMap<>();
        for (DependencyRecord edge : edges) {
            if (!flights.containsKey(edge.sourceFlightId()) || !flights.containsKey(edge.targetFlightId())) {
                continue;
            }
            incoming.computeIfAbsent(edge.targetFlightId(), k -> new ArrayList<>()).add(edge);
            outgoing.computeIfAbsent(edge.sourceFlightId(), k -> new ArrayList<>()).add(edge);
        }

        // Shortest distance from the seeds through loaded flights only, within the maximum depth.
        Map<UUID, Integer> hops = new LinkedHashMap<>();
        seeds.keySet().forEach(id -> hops.put(id, 0));
        Set<UUID> beyondDepth = new LinkedHashSet<>();
        Deque<UUID> queue = new ArrayDeque<>(seeds.keySet());
        while (!queue.isEmpty()) {
            UUID id = queue.poll();
            int distance = hops.get(id);
            for (DependencyRecord edge : outgoing.getOrDefault(id, List.of())) {
                UUID target = edge.targetFlightId();
                if (hops.containsKey(target)) {
                    continue;
                }
                if (distance + 1 > maxDepth) {
                    beyondDepth.add(target);
                    continue;
                }
                hops.put(target, distance + 1);
                queue.add(target);
            }
        }
        Set<UUID> reachable = hops.keySet();
        beyondDepth.removeAll(reachable);
        Set<UUID> unreachable = new LinkedHashSet<>(flights.keySet());
        unreachable.removeAll(reachable);
        unreachable.removeAll(beyondDepth);

        // Kahn's algorithm over the reachable flights, earliest departure first among the ready ones.
        Comparator<UUID> byTime = Comparator
                .comparing((UUID id) -> flights.get(id).scheduledDeparture(), Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(id -> hops.getOrDefault(id, Integer.MAX_VALUE))
                .thenComparing(id -> flights.get(id).flightNumber(), Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Comparator.naturalOrder());
        Map<UUID, Integer> pending = new HashMap<>();
        for (UUID id : reachable) {
            if (seeds.containsKey(id)) {
                pending.put(id, 0);
                continue;
            }
            int count = 0;
            for (DependencyRecord edge : incoming.getOrDefault(id, List.of())) {
                if (reachable.contains(edge.sourceFlightId())) {
                    count++;
                }
            }
            pending.put(id, count);
        }
        PriorityQueue<UUID> ready = new PriorityQueue<>(byTime);
        reachable.stream().filter(id -> pending.get(id) == 0).forEach(ready::add);
        Set<UUID> remaining = new HashSet<>(reachable);

        Map<UUID, Evaluated> results = new LinkedHashMap<>();
        List<UUID> order = new ArrayList<>();
        List<ConnectionRisk> risks = new ArrayList<>();
        int loopEdges = 0;
        while (!remaining.isEmpty()) {
            UUID id;
            if (!ready.isEmpty()) {
                id = ready.poll();
                if (!remaining.contains(id)) {
                    continue;
                }
            } else {
                // A dependency loop: evaluate its earliest flight with what is known so far.
                id = remaining.stream().min(byTime).orElseThrow();
                for (DependencyRecord edge : incoming.getOrDefault(id, List.of())) {
                    if (remaining.contains(edge.sourceFlightId())) {
                        loopEdges++;
                    }
                }
            }
            remaining.remove(id);
            Seed seed = seeds.get(id);
            Evaluated result = seed != null
                    ? new Evaluated(seed.delayMinutes(), null, null, null, seed.decided(), seed.note())
                    : evaluateFlight(flights.get(id), incoming.getOrDefault(id, List.of()), results, flights, hops,
                    settings, effects, risks);
            results.put(id, result);
            order.add(id);
            for (DependencyRecord edge : outgoing.getOrDefault(id, List.of())) {
                UUID target = edge.targetFlightId();
                if (remaining.contains(target) && pending.containsKey(target)) {
                    int left = pending.merge(target, -1, Integer::sum);
                    if (left <= 0) {
                        ready.add(target);
                    }
                }
            }
        }
        if (loopEdges > 0) {
            notes.add(loopEdges + " dependency(ies) closing a loop were ignored (a flight cannot wait for itself)");
        }
        return new Evaluation(results, order, hops, risks, unreachable, beyondDepth, notes);
    }

    /** The delay one flight inherits: the strongest of its incoming dependencies whose source is evaluated. */
    private static Evaluated evaluateFlight(NetworkFlight flight, List<DependencyRecord> incoming,
                                            Map<UUID, Evaluated> evaluated, Map<UUID, NetworkFlight> flights,
                                            Map<UUID, Integer> hops, PropagationSettings settings,
                                            DecisionEffects effects, List<ConnectionRisk> risks) {
        int induced = -1;
        Integer slack = null;
        DependencyRecord via = null;
        DependencyRecord tightestConnection = null;
        Integer tightestConnectionSlack = null;
        boolean crewHandled = false;
        List<String> connectionNotes = new ArrayList<>();
        List<DependencyRecord> ordered = new ArrayList<>(incoming);
        ordered.sort(Comparator.comparing((DependencyRecord e) -> hops.getOrDefault(e.sourceFlightId(), Integer.MAX_VALUE))
                .thenComparing(DependencyRecord::dependencyId));
        for (DependencyRecord edge : ordered) {
            Evaluated source = evaluated.get(edge.sourceFlightId());
            NetworkFlight sourceFlight = flights.get(edge.sourceFlightId());
            if (source == null || sourceFlight == null) {
                continue;   // not evaluated (loop) or not loaded
            }
            int edgeSlack = slackMinutes(edge, sourceFlight, flight, settings);
            int shortfall = Math.max(0, source.expectedDelayMinutes() - edgeSlack);
            if (edge.type() == DependencyType.PASSENGER_CONNECTION) {
                if (tightestConnection == null || edgeSlack < tightestConnectionSlack) {
                    tightestConnection = edge;
                    tightestConnectionSlack = edgeSlack;
                }
                if (shortfall > 0 && flight.open() && !effects.connectionHandled(sourceFlight.flightId(), flight.flightId())) {
                    Integer passengers = intMetadata(edge, "connecting_passengers");
                    risks.add(new ConnectionRisk(edge.dependencyId(), sourceFlight.flightId(), flight.flightId(),
                            shortfall, passengers, minimumConnection(edge, settings)));
                    connectionNotes.add("Connection from " + sourceFlight.flightNumber() + " short by " + shortfall
                            + " min" + (passengers == null ? "" : " (" + passengers + " passengers)"));
                }
                continue;
            }
            int value = switch (edge.type()) {
                case CREW_ROTATION -> {
                    if (effects.crewArranged(flight.flightId())) {
                        crewHandled = crewHandled || shortfall > 0;
                        yield 0;
                    }
                    yield shortfall;
                }
                case OPERATIONAL_CONSTRAINT -> (int) Math.round(shortfall * clampWeight(edge.impactWeight()));
                default -> shortfall;
            };
            // Strongest constraint wins; on a tie the tighter slack, then the nearer source.
            if (via == null || value > induced || (value == induced && edgeSlack < slack)) {
                induced = value;
                via = edge;
                slack = edgeSlack;
            }
        }
        DependencyType cause = via == null ? null : via.type();
        if (via == null && tightestConnection != null) {
            via = tightestConnection;
            slack = tightestConnectionSlack;
            cause = DependencyType.PASSENGER_CONNECTION;
            induced = 0;
        }
        induced = Math.max(0, induced);

        Optional<Integer> override = effects.delayOverride(flight.flightId());
        int expected;
        List<String> parts = new ArrayList<>();
        boolean decided = false;
        if (flight.cancelled()) {
            expected = 0;
            parts.add((flight.status() == FlightInstanceStatus.DIVERTED ? "Diverted" : "Cancelled")
                    + ": carries no delay onwards");
        } else if (flight.departed()) {
            // Its delay is a fact now: upstream changes no longer move it, but the recorded delay still
            // reaches the flights that wait for it.
            expected = flight.delayMinutes();
            parts.add(expected > 0 ? "Already departed: its recorded delay of " + expected + " min is carried onwards"
                    : "Already departed on time: not affected");
        } else if (override.isPresent()) {
            expected = override.get();
            decided = true;
            parts.add("Delay set by an accepted decision");
        } else {
            expected = Math.max(induced, flight.delayMinutes());
            if (crewHandled) {
                parts.add("Reserve crew arranged by an accepted decision");
            }
            if (induced == 0 && slack != null && cause != DependencyType.PASSENGER_CONNECTION && !crewHandled) {
                parts.add("Absorbed by " + slack + " min of slack");
            }
            if (flight.delayMinutes() > induced && flight.delayMinutes() > 0) {
                parts.add("Recorded delay of " + flight.delayMinutes() + " min is larger than the induced "
                        + induced + " min and is kept");
            }
        }
        parts.addAll(connectionNotes);
        String note = parts.isEmpty() ? null : String.join("; ", parts);
        return new Evaluated(expected, via, slack, cause, decided, note);
    }

    private static double clampWeight(double weight) {
        if (Double.isNaN(weight)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, weight));
    }

    /** Minutes the connection can absorb: scheduled gap minus the minimum connection or turnaround time. */
    static int slackMinutes(DependencyRecord edge, NetworkFlight source, NetworkFlight target,
                            PropagationSettings settings) {
        // Aircraft, crew and passengers continue after the source lands. An operational constraint between
        // two departures from the same airport (shared resource) is measured between the departures.
        boolean departureSeparation = edge.type() == DependencyType.OPERATIONAL_CONSTRAINT
                && !source.destination().equals(target.origin());
        long gap = departureSeparation
                ? Duration.between(source.scheduledDeparture(), target.scheduledDeparture()).toMinutes()
                : Duration.between(source.scheduledArrival(), target.scheduledDeparture()).toMinutes();
        int minimum = departureSeparation
                ? (edge.minimumConnectionMinutes() == null ? 0 : edge.minimumConnectionMinutes())
                : minimumConnection(edge, settings);
        return (int) Math.max(0, gap - minimum);
    }

    static int minimumConnection(DependencyRecord edge, PropagationSettings settings) {
        if (edge.minimumConnectionMinutes() != null) {
            return edge.minimumConnectionMinutes();
        }
        return switch (edge.type()) {
            case AIRCRAFT_ROTATION -> settings.defaultTurnaroundMinutes();
            case CREW_ROTATION -> settings.defaultCrewConnectionMinutes();
            case PASSENGER_CONNECTION -> settings.defaultPassengerConnectionMinutes();
            case OPERATIONAL_CONSTRAINT -> 0;
        };
    }

    private static Integer intMetadata(DependencyRecord edge, String key) {
        Object value = edge.metadata() == null ? null : edge.metadata().get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        return null;
    }

    private static List<AirportImpact> airports(List<PlannedFlight> planned, int maxDepth) {
        Map<String, Integer> hops = new LinkedHashMap<>();
        Map<String, Involvement> roles = new HashMap<>();
        Map<String, List<UUID>> departing = new HashMap<>();
        Map<String, List<UUID>> arriving = new HashMap<>();
        Map<String, Integer> maxDelay = new HashMap<>();
        for (PlannedFlight flight : planned) {
            String origin = flight.flight().origin();
            Involvement role = flight.hop() == 0 ? Involvement.ORIGIN : Involvement.DEPARTURES;
            add(hops, roles, origin, flight.hop(), role);
            departing.computeIfAbsent(origin, k -> new ArrayList<>()).add(flight.flightId());
            maxDelay.merge(origin, flight.expectedDelayMinutes(), Math::max);
            int arrivalHop = flight.hop() + 1;
            if (arrivalHop <= maxDepth) {
                String destination = flight.flight().destination();
                add(hops, roles, destination, arrivalHop, Involvement.ARRIVALS);
                arriving.computeIfAbsent(destination, k -> new ArrayList<>()).add(flight.flightId());
                maxDelay.merge(destination, flight.expectedDelayMinutes(), Math::max);
            }
        }
        List<AirportImpact> result = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : hops.entrySet()) {
            String code = entry.getKey();
            result.add(new AirportImpact(code, entry.getValue(), roles.get(code),
                    List.copyOf(departing.getOrDefault(code, List.of())),
                    List.copyOf(arriving.getOrDefault(code, List.of())),
                    maxDelay.getOrDefault(code, 0)));
        }
        result.sort(Comparator.comparingInt(AirportImpact::hop).thenComparing(AirportImpact::airportCode));
        return Collections.unmodifiableList(result);
    }

    private static void add(Map<String, Integer> hops, Map<String, Involvement> roles, String airport, int hop,
                            Involvement role) {
        hops.merge(airport, hop, Math::min);
        roles.merge(airport, role, Involvement::merge);
    }
}
