package com.aerosync.propagation;

import com.aerosync.model.FlightInstance;
import com.aerosync.propagation.ProposalEngine.SwapCandidate;
import com.aerosync.repository.FlightInstanceRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Swap partners for a delayed flight: later departures from the same airport
 * (within the swap window) that have not started, flown by an active aircraft
 * of the same (or an explicitly interchangeable) type and the same operator,
 * whose aircraft is demonstrably at the airport: the leg that brings it there
 * is recorded and not cancelled or diverted ({@link SwapFeasibility}).
 *
 * <p>Whether a candidate is worth it for the network is decided by
 * {@link ProposalEngine}, which simulates both rotations.</p>
 */
@Slf4j
@Component
public class JpaSwapCandidateFinder implements ProposalEngine.SwapCandidateFinder {

    private final FlightInstanceRepository flights;
    private final SwapRules rules;

    public JpaSwapCandidateFinder(FlightInstanceRepository flights) {
        this(flights, SwapRules.sameTypeOnly());
    }

    @Autowired
    public JpaSwapCandidateFinder(FlightInstanceRepository flights,
                                  @Value("${aerosync.propagation.swap-compatible-types:}") String compatibleTypes) {
        this(flights, SwapRules.parse(compatibleTypes));
    }

    public JpaSwapCandidateFinder(FlightInstanceRepository flights, SwapRules rules) {
        this.flights = flights;
        this.rules = rules;
    }

    @Override
    public List<SwapCandidate> find(NetworkFlight flight, PropagationSettings settings) {
        if (flight.aircraftType() == null || flight.aircraftId() == null) {
            return List.of();
        }
        Instant windowEnd = flight.scheduledDeparture().plus(settings.swapWindow());
        List<FlightInstance> departures = flights.findDeparturesInWindow(flight.origin(), flight.scheduledDeparture(),
                windowEnd);
        List<FlightInstance> partners = new ArrayList<>();
        for (FlightInstance f : departures) {
            if (f.getAircraft() == null || f.getFlightId().equals(flight.flightId())
                    || f.getAircraft().getAircraftId().equals(flight.aircraftId())
                    || !f.getSchedule().getScheduledDeparture().isAfter(flight.scheduledDeparture())
                    || !SwapFeasibility.reassignable(f.getStatus())) {
                continue;
            }
            String rejection = SwapFeasibility.aircraftRejection(f.getAircraft(), flight.airline(),
                    flight.aircraftType(), flight.aircraftAirline(), f.getSchedule().getOperatingAirline(), rules);
            if (rejection != null) {
                log.debug("swap candidate {} for {} rejected: {}", f.getSchedule().getFlightNumber(),
                        flight.flightNumber(), rejection);
                continue;
            }
            partners.add(f);
        }
        if (partners.isEmpty()) {
            return List.of();
        }
        Set<UUID> aircraftIds = partners.stream().map(f -> f.getAircraft().getAircraftId()).collect(Collectors.toSet());
        Map<UUID, List<FlightInstance>> legsByAircraft = flights
                .findByAircraftInWindow(aircraftIds, flight.scheduledDeparture().minus(SwapFeasibility.LOOKBACK), windowEnd)
                .stream().collect(Collectors.groupingBy(f -> f.getAircraft().getAircraftId()));

        int turnaround = settings.defaultTurnaroundMinutes();
        List<SwapCandidate> result = new ArrayList<>();
        for (FlightInstance partner : partners) {
            SwapFeasibility.Result availability = SwapFeasibility.partnerAvailability(partner,
                    legsByAircraft.getOrDefault(partner.getAircraft().getAircraftId(), List.of()), flight.origin(),
                    turnaround, flight.scheduledDeparture());
            if (!availability.available()) {
                log.debug("swap candidate {} for {} rejected: {}", partner.getSchedule().getFlightNumber(),
                        flight.flightNumber(), availability.rejection());
                continue;
            }
            result.add(new SwapCandidate(NetworkFlight.of(partner), availability.availability().availableAt(),
                    turnaround, availability.availability().evidence(), availability.availability().detail(),
                    rules.compatibilityDetail(flight.aircraftType(), partner.getAircraft().getAircraftType())));
        }
        return result;
    }
}
