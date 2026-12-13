package com.aerosync.evaluation;

import com.aerosync.datasource.DataSources;
import com.aerosync.exception.OperationNotAvailableException;
import com.aerosync.model.ExternalFlightStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pre-departure inputs of the delay model for a real flight, and the leakage rules. */
class EvaluationFeatureBuilderTest {

    private static final Instant NOW = Instant.parse("2026-11-18T02:00:00Z");
    private static final EvaluationSettings SETTINGS = EvaluationSettings.defaults();

    /** AI101 BOM-DEL, Wednesday 18 Nov 2026 09:35 IST = 04:05 UTC. */
    static ExternalFlightStatus scheduled() {
        return ExternalFlightStatus.builder().dataSource(DataSources.AVIATIONSTACK).flightIata("AI101")
                .flightDate(LocalDate.parse("2026-11-18")).departureIata("BOM").arrivalIata("DEL")
                .flightStatus("scheduled").scheduledDeparture(Instant.parse("2026-11-18T04:05:00Z"))
                .departureTimezone("Asia/Kolkata").retrievedAt(NOW).firstRetrievedAt(NOW).build();
    }

    @Test
    void scheduleInputsAreTheLocalDepartureTimeAndTheRoute() {
        EvaluationFeatureBuilder.Features f = EvaluationFeatureBuilder.build(scheduled(), NOW, SETTINGS, a -> Optional.empty());
        assertEquals(9, f.request().get("departure_hour"), "local hour at BOM, not UTC (4)");
        assertEquals(2, f.request().get("day_of_week"), "Wednesday with Monday = 0, as in the training data");
        assertEquals(11, f.request().get("month"));
        assertEquals("BOM", f.request().get("origin_airport"));
        assertEquals("DEL", f.request().get("destination_airport"));
        double distance = (double) f.request().get("route_distance_km");
        assertTrue(distance > 1100 && distance < 1160, "great-circle BOM-DEL: " + distance);
        assertEquals("SCHEDULE", f.provenance().get("departure_hour"));
        assertEquals("REFERENCE_DATA", f.provenance().get("route_distance_km"));
    }

    @Test
    void inputsWithoutARealSourceAreImputedAndFlagged() {
        EvaluationFeatureBuilder.Features f = EvaluationFeatureBuilder.build(scheduled(), NOW, SETTINGS, a -> Optional.empty());
        assertEquals(7.5, f.request().get("crew_duty_hours"));
        assertEquals(0.30, f.request().get("historical_delay_rate"));
        assertEquals(11, f.request().get("aircraft_age"));
        assertEquals(54, f.request().get("gate_turnaround_mins"));
        assertEquals("IMPUTED_TRAINING_MEDIAN", f.provenance().get("crew_duty_hours"));
        assertEquals("IMPUTED_TRAINING_MEDIAN", f.provenance().get("weather_score"));
        assertEquals("IMPUTED_DEFAULT", f.provenance().get("aircraft_type"));
        assertEquals(6, f.imputedCount());
    }

    @Test
    void observedWeatherAndAReportedAircraftTypeAreUsedWhenAvailable() {
        ExternalFlightStatus status = scheduled();
        status.setAircraftType("A321");
        EvaluationFeatureBuilder.Features f = EvaluationFeatureBuilder.build(status, NOW, SETTINGS,
                a -> Optional.of(new EvaluationFeatureBuilder.WeatherObservation(2, NOW.minusSeconds(600))));
        assertEquals(2, f.request().get("weather_score"));
        assertEquals("OBSERVED_WEATHER", f.provenance().get("weather_score"));
        assertEquals("A321", f.request().get("aircraft_type"));
        assertEquals("PROVIDER", f.provenance().get("aircraft_type"));
        assertEquals(4, f.imputedCount());
    }

    @Test
    void everyInputCarriesTheExactReasonForItsValue() {
        ExternalFlightStatus status = scheduled();
        status.setAircraftType("B77W");
        EvaluationFeatureBuilder.Features f = EvaluationFeatureBuilder.build(status, NOW, SETTINGS, a -> Optional.empty());
        assertEquals(f.provenance().keySet(), f.notes().keySet(), "a reason for every model input");
        assertTrue(((String) f.notes().get("crew_duty_hours")).startsWith("No real crew data"));
        assertTrue(((String) f.notes().get("crew_duty_hours")).contains("training median 7.5"));
        assertTrue(((String) f.notes().get("historical_delay_rate")).startsWith("No real route-history source"));
        assertTrue(((String) f.notes().get("aircraft_age")).startsWith("Aircraft age unavailable"));
        assertTrue(((String) f.notes().get("gate_turnaround_mins")).startsWith("Gate turnaround unavailable"));
        assertTrue(((String) f.notes().get("weather_score")).startsWith("No weather observation at BOM"));
        assertTrue(((String) f.notes().get("aircraft_type")).contains("B77W is not one the model was trained on"));
        assertTrue(((String) f.notes().get("aircraft_type")).endsWith("fallback A320 used"));
        assertTrue(((String) f.notes().get("departure_hour")).contains("09:35 in Asia/Kolkata"));
        assertEquals("Asia/Kolkata", f.departureTimezone());

        status.setAircraftType(null);
        EvaluationFeatureBuilder.Features none = EvaluationFeatureBuilder.build(status, NOW, SETTINGS,
                a -> Optional.of(new EvaluationFeatureBuilder.WeatherObservation(1, NOW.minusSeconds(300))));
        assertTrue(((String) none.notes().get("aircraft_type")).startsWith("The provider reported no aircraft type"));
        assertTrue(((String) none.notes().get("weather_score")).startsWith("Weather observed at BOM at "));
    }

    @Test
    void withoutAProviderZoneTheReferenceZoneIsUsedAndSaidSo() {
        ExternalFlightStatus status = scheduled();
        status.setDepartureTimezone(null);
        EvaluationFeatureBuilder.Features f = EvaluationFeatureBuilder.build(status, NOW, SETTINGS, a -> Optional.empty());
        assertEquals("Asia/Kolkata", f.departureTimezone());
        assertTrue(((String) f.notes().get("departure_hour")).contains("reference time zone of BOM (the provider sent none)"));

        status.setDepartureTimezone("Mars/Olympus");
        EvaluationFeatureBuilder.Features bad = EvaluationFeatureBuilder.build(status, NOW, SETTINGS, a -> Optional.empty());
        assertEquals(9, bad.request().get("departure_hour"));
        assertTrue(((String) bad.notes().get("departure_hour")).contains("'Mars/Olympus' is not a known zone"));
    }

    @Test
    void anObservationFromTheFutureIsNotUsed() {
        EvaluationFeatureBuilder.Features f = EvaluationFeatureBuilder.build(scheduled(), NOW, SETTINGS,
                a -> Optional.of(new EvaluationFeatureBuilder.WeatherObservation(3, NOW.plusSeconds(60))));
        assertEquals("IMPUTED_TRAINING_MEDIAN", f.provenance().get("weather_score"));
    }

    @Test
    void estimatedActualAndDelayFieldsNeverInfluenceTheInputs() {
        ExternalFlightStatus clean = scheduled();
        ExternalFlightStatus withLateInformation = scheduled();
        withLateInformation.setEstimatedDeparture(Instant.parse("2026-11-18T06:00:00Z"));
        withLateInformation.setDepartureDelayMinutes(115);
        withLateInformation.setEstimatedArrival(Instant.parse("2026-11-18T08:30:00Z"));
        withLateInformation.setArrivalDelayMinutes(110);
        assertEquals(EvaluationFeatureBuilder.build(clean, NOW, SETTINGS, a -> Optional.empty()).request(),
                EvaluationFeatureBuilder.build(withLateInformation, NOW, SETTINGS, a -> Optional.empty()).request());
    }

    @Test
    void aFlightThatDepartedOrWhoseDepartureTimePassedIsRefused() {
        ExternalFlightStatus departed = scheduled();
        departed.setActualDeparture(Instant.parse("2026-11-18T01:55:00Z"));
        assertThrows(OperationNotAvailableException.class,
                () -> EvaluationFeatureBuilder.build(departed, NOW, SETTINGS, a -> Optional.empty()));

        for (String status : new String[]{"active", "landed", "cancelled", "diverted", "incident", null}) {
            ExternalFlightStatus s = scheduled();
            s.setFlightStatus(status);
            assertThrows(OperationNotAvailableException.class,
                    () -> EvaluationFeatureBuilder.build(s, NOW, SETTINGS, a -> Optional.empty()), String.valueOf(status));
        }
        assertThrows(OperationNotAvailableException.class, () -> EvaluationFeatureBuilder.build(scheduled(),
                Instant.parse("2026-11-18T04:05:00Z"), SETTINGS, a -> Optional.empty()), "at departure is too late");
    }

    @Test
    void airportsTheModelCannotEncodeAreRefusedRatherThanMisencoded() {
        ExternalFlightStatus status = scheduled();
        status.setArrivalIata("COK");
        OperationNotAvailableException ex = assertThrows(OperationNotAvailableException.class,
                () -> EvaluationFeatureBuilder.build(status, NOW, SETTINGS, a -> Optional.empty()));
        assertTrue(ex.getMessage().contains("no encoding for airport COK"));
    }

    @Test
    void theReferenceTimeZoneIsUsedWhenTheProviderSendsNone() {
        ExternalFlightStatus status = scheduled();
        status.setDepartureTimezone(null);
        assertEquals(9, EvaluationFeatureBuilder.build(status, NOW, SETTINGS, a -> Optional.empty())
                .request().get("departure_hour"));
    }
}
