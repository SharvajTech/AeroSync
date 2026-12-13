package com.aerosync.service;

import com.aerosync.model.Disruption;
import com.aerosync.model.Flight;
import com.aerosync.repository.FlightRepository;
import com.aerosync.propagation.PropagationSettings;
import com.aerosync.security.AirportScope;
import com.aerosync.synthetic.SyntheticNetworkGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class CascadeService {

    private final FlightRepository           flightRepository;
    private final DisruptionService          disruptionService;
    private final ResolutionAlgorithmService algorithmService;

    // Resolve cascading disruptions from origin flight
    // Finds all connected flights and resolves them algorithmically
    public Map<String, Object> resolveCascade(
            String originFlightId, int delayMinutes) {
        return resolveCascade(originFlightId, delayMinutes, AirportScope.unrestricted());
    }

    // Stage 3: only connected flights departing from an airport in scope are
    // disrupted and re-resolved; flights of other airports are left to the
    // users of those airports and are not listed.
    public Map<String, Object> resolveCascade(
            String originFlightId, int delayMinutes, AirportScope scope) {

        log.info("🔗 Cascade resolution from: {} delay: {}min",
                originFlightId, delayMinutes);

        Flight origin = flightRepository
                .findByFlightId(originFlightId)
                .orElseThrow(() -> new RuntimeException(
                        "Flight not found: " + originFlightId));

        // Find all flights that depart FROM origin's destination
        List<Flight> connected = flightRepository
                .findByOriginAndStatus(
                        origin.getDestination(),
                        Flight.FlightStatus.SCHEDULED);

        boolean connectionAirportInScope = scope.canOperate(origin.getDestination());
        if (!connectionAirportInScope) {
            connected = List.of();
        }

        log.info("Found {} connected flights", connected.size());

        List<Map<String, Object>> cascadeResolutions = new ArrayList<>();
        int totalCost = 0;

        for (Flight flight : connected) {
            // Slack-aware: the connecting flight inherits max(0, delay - slack). Legacy flights record no
            // aircraft, crew or passenger relationship, so the dependency itself is an assumption (worst case:
            // the flight waits for the inbound); the slack is computed when the schedule allows it.
            Slack slack = slack(origin, flight);
            if (slack.independent()) {
                continue;   // departs before the inbound can arrive: it cannot be waiting for it
            }
            int propagatedDelay = Math.max(0, delayMinutes - (slack.minutes() == null ? 0 : slack.minutes()));

            if (propagatedDelay <= 15) continue;

            // Trigger disruption
            Disruption cascade = disruptionService.triggerDisruption(
                    flight.getFlightId(),
                    Disruption.DisruptionType.CASCADING_DELAY,
                    propagatedDelay
            );

            // Resolve algorithmically
            Map<String, Object> resolution =
                    algorithmService.resolveAlgorithmically(
                            cascade, flight);

            resolution.put("cascaded_from", originFlightId);
            resolution.put("propagated_delay", propagatedDelay);
            resolution.put("slack_minutes", slack.minutes());
            resolution.put("slack_basis", slack.basis());
            resolution.put("dependency", "ASSUMED: the legacy flight table records no aircraft, crew or "
                    + "passenger relationship");
            cascadeResolutions.add(resolution);

            totalCost += propagatedDelay * 150;
            log.info("  ↳ Cascade resolved: {} delay:{}min",
                    flight.getFlightId(), propagatedDelay);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("origin_flight",       originFlightId);
        result.put("initial_delay",       delayMinutes);
        result.put("flights_cascaded",    cascadeResolutions.size());
        result.put("cascade_resolutions", cascadeResolutions);
        result.put("total_cascade_cost",  totalCost);
        if (!connectionAirportInScope) {
            result.put("cascade_scope_note", "Connecting flights departing from " + origin.getDestination()
                    + " were not changed: that airport is outside your authorized airports.");
        }
        return result;
    }

    /** Minimum time between the inbound arrival and the connecting departure (default turnaround). */
    static final int MINIMUM_CONNECTION_MINUTES = PropagationSettings.defaults().defaultTurnaroundMinutes();

    /**
     * @param minutes     slack, or null when the schedule does not allow computing it (then none is assumed)
     * @param independent the connecting flight departs before the inbound is scheduled to arrive
     */
    record Slack(Integer minutes, boolean independent, String basis) {
    }

    /**
     * Slack of a legacy connection: scheduled gap between the inbound's estimated arrival (scheduled
     * departure plus the estimated block time for its distance and type; legacy flights have no arrival
     * time) and the connecting departure, minus the minimum connection time.
     */
    static Slack slack(Flight inbound, Flight connecting) {
        if (inbound.getScheduledDeparture() == null || connecting.getScheduledDeparture() == null
                || inbound.getRouteDistanceKm() == null) {
            return new Slack(null, false, "UNKNOWN: scheduled times or route distance missing; no slack assumed");
        }
        LocalDateTime estimatedArrival = inbound.getScheduledDeparture().plusMinutes(
                SyntheticNetworkGenerator.blockMinutes(inbound.getRouteDistanceKm(), inbound.getAircraftType()));
        long gap = Duration.between(estimatedArrival, connecting.getScheduledDeparture()).toMinutes();
        if (gap < 0) {
            return new Slack(null, true, "Departs before the inbound is scheduled to arrive");
        }
        int slack = (int) Math.max(0, gap - MINIMUM_CONNECTION_MINUTES);
        return new Slack(slack, false, gap + " min scheduled gap after the estimated arrival - "
                + MINIMUM_CONNECTION_MINUTES + " min minimum connection");
    }
}
