package com.aerosync.service;

import com.aerosync.model.Disruption;
import com.aerosync.model.Flight;
import com.aerosync.repository.FlightRepository;
import com.aerosync.security.AirportScope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A cascade only disrupts and re-resolves flights of the user's airports. */
@ExtendWith(MockitoExtension.class)
class CascadeServiceScopeTest {

    @Mock private FlightRepository flightRepository;
    @Mock private DisruptionService disruptionService;
    @Mock private ResolutionAlgorithmService algorithmService;

    private CascadeService cascadeService;

    @BeforeEach
    void setUp() {
        cascadeService = new CascadeService(flightRepository, disruptionService, algorithmService);
    }

    private static Flight flight(String id, String origin, String destination) {
        Flight flight = new Flight();
        flight.setFlightId(id);
        flight.setOrigin(origin);
        flight.setDestination(destination);
        flight.setStatus(Flight.FlightStatus.SCHEDULED);
        return flight;
    }

    @Test
    void connectingFlightsOfAnotherAirportAreLeftAlone() {
        when(flightRepository.findByFlightId("AI-900")).thenReturn(Optional.of(flight("AI-900", "BOM", "DEL")));

        Map<String, Object> result = cascadeService.resolveCascade("AI-900", 120, AirportScope.of("BOM"));

        assertEquals(0, result.get("flights_cascaded"));
        assertTrue(((String) result.get("cascade_scope_note")).contains("DEL"));
        verify(disruptionService, never()).triggerDisruption(anyString(), any(), anyInt());
        verify(algorithmService, never()).resolveAlgorithmically(any(), any());
    }

    @Test
    void connectingFlightsOfTheUsersAirportsAreCascaded() {
        Flight connecting = flight("AI-901", "DEL", "BLR");
        Disruption cascade = new Disruption();
        when(flightRepository.findByFlightId("AI-900")).thenReturn(Optional.of(flight("AI-900", "BOM", "DEL")));
        when(flightRepository.findByOriginAndStatus("DEL", Flight.FlightStatus.SCHEDULED))
                .thenReturn(List.of(connecting));
        // No schedule on these flights: the slack is unknown and none is assumed (no fixed multiplier).
        when(disruptionService.triggerDisruption("AI-901", Disruption.DisruptionType.CASCADING_DELAY, 120))
                .thenReturn(cascade);
        when(algorithmService.resolveAlgorithmically(cascade, connecting)).thenReturn(new LinkedHashMap<>());

        Map<String, Object> result = cascadeService.resolveCascade("AI-900", 120, AirportScope.of("BOM", "DEL"));

        assertEquals(1, result.get("flights_cascaded"));
        assertFalse(result.containsKey("cascade_scope_note"));
    }

    @Test
    void thePropagatedDelayIsTheDelayMinusTheSlackOfTheConnection() {
        Flight inbound = flight("AI-900", "BOM", "DEL");
        inbound.setScheduledDeparture(LocalDateTime.of(2026, 11, 12, 6, 0));
        inbound.setRouteDistanceKm(1150.0);
        inbound.setAircraftType("A320");
        // Estimated block time for 1150 km on an A320: 35 + 1150 / 12.5 = 127 -> 125 min: arrives 08:05.
        Flight connecting = flight("AI-901", "DEL", "BLR");
        connecting.setScheduledDeparture(LocalDateTime.of(2026, 11, 12, 9, 0));   // 55 min gap, 35 min minimum
        Flight early = flight("AI-902", "DEL", "HYD");
        early.setScheduledDeparture(LocalDateTime.of(2026, 11, 12, 7, 0));        // leaves before AI-900 lands
        Flight relaxed = flight("AI-903", "DEL", "MAA");
        relaxed.setScheduledDeparture(LocalDateTime.of(2026, 11, 12, 11, 0));     // 175 min gap: absorbs 120

        Disruption cascade = new Disruption();
        when(flightRepository.findByFlightId("AI-900")).thenReturn(Optional.of(inbound));
        when(flightRepository.findByOriginAndStatus("DEL", Flight.FlightStatus.SCHEDULED))
                .thenReturn(List.of(connecting, early, relaxed));
        when(disruptionService.triggerDisruption("AI-901", Disruption.DisruptionType.CASCADING_DELAY, 100))
                .thenReturn(cascade);
        when(algorithmService.resolveAlgorithmically(cascade, connecting)).thenReturn(new LinkedHashMap<>());

        Map<String, Object> result = cascadeService.resolveCascade("AI-900", 120, AirportScope.of("BOM", "DEL"));

        assertEquals(1, result.get("flights_cascaded"));
        @SuppressWarnings("unchecked")
        Map<String, Object> resolution = ((List<Map<String, Object>>) result.get("cascade_resolutions")).get(0);
        assertEquals(100, resolution.get("propagated_delay"));   // 120 - (55 - 35)
        assertEquals(20, resolution.get("slack_minutes"));
        assertTrue(((String) resolution.get("dependency")).startsWith("ASSUMED"));
        verify(disruptionService, never()).triggerDisruption(eq("AI-902"), any(), anyInt());
        verify(disruptionService, never()).triggerDisruption(eq("AI-903"), any(), anyInt());
    }

    @Test
    void slackIsUnknownWithoutASchedule() {
        CascadeService.Slack slack = CascadeService.slack(flight("A", "BOM", "DEL"), flight("B", "DEL", "BLR"));
        assertEquals(null, slack.minutes());
        assertFalse(slack.independent());
        assertTrue(slack.basis().startsWith("UNKNOWN"));
    }
}
