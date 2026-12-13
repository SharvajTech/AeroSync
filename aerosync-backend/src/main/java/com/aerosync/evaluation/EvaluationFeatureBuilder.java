package com.aerosync.evaluation;

import com.aerosync.exception.OperationNotAvailableException;
import com.aerosync.model.ExternalFlightStatus;
import com.aerosync.synthetic.ReferenceAirports;
import com.aerosync.synthetic.ReferenceAirports.ReferenceAirport;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Builds the delay model's inputs for a real flight from pre-departure
 * information only.
 *
 * <p><b>Leakage rule:</b> only the schedule, reference data and conditions
 * observed at prediction time are used. The provider's estimated and actual
 * times, its delay figure and its status after "scheduled" are never read
 * here, and a flight that has departed (or whose scheduled departure has
 * passed) is refused.</p>
 *
 * <p>The model was trained on a synthetic dataset with inputs AeroSync has no
 * real source for (crew duty hours, aircraft age, the route's historical
 * delay rate, gate turnaround). For a real flight these are filled with the
 * training data's median and flagged {@code IMPUTED_TRAINING_MEDIAN}; the
 * feature definitions themselves are those of {@code aerosync-ml/main.py}
 * and are not changed. Every evaluation records the provenance of each
 * input and how many were imputed.</p>
 */
public final class EvaluationFeatureBuilder {

    public static final String SCHEDULE = "SCHEDULE";
    public static final String REFERENCE_DATA = "REFERENCE_DATA";
    public static final String OBSERVED_WEATHER = "OBSERVED_WEATHER";
    public static final String PROVIDER = "PROVIDER";
    public static final String IMPUTED_TRAINING_MEDIAN = "IMPUTED_TRAINING_MEDIAN";
    public static final String IMPUTED_DEFAULT = "IMPUTED_DEFAULT";

    /** Medians of aerosync-ml/data/flight_data.csv (read once, never modified). */
    static final double MEDIAN_CREW_DUTY_HOURS = 7.5;
    static final double MEDIAN_HISTORICAL_DELAY_RATE = 0.30;
    static final int MEDIAN_AIRCRAFT_AGE = 11;
    static final int MEDIAN_GATE_TURNAROUND_MINUTES = 54;
    static final int MEDIAN_WEATHER_SCORE = 0;
    /** Used when the provider reports no type the model knows (the training types are equally frequent). */
    static final String DEFAULT_AIRCRAFT_TYPE = "A320";

    /** A weather observation available at prediction time. */
    public record WeatherObservation(int score, Instant observedAt) {
    }

    /** Current weather at an airport, empty when none is available. */
    @FunctionalInterface
    public interface WeatherLookup {
        Optional<WeatherObservation> current(String airportIata);
    }

    /**
     * The model request and where each value came from.
     *
     * @param request           JSON body of {@code POST /predict}
     * @param provenance        input name → source
     * @param notes             input name → why this value was used (for an imputed input, the exact reason)
     * @param departureTimezone IANA zone of the departure airport the schedule inputs were computed in
     */
    public record Features(Map<String, Object> request, Map<String, Object> provenance, Map<String, Object> notes,
                           int imputedCount, Instant scheduledDeparture, String departureTimezone) {
    }

    private EvaluationFeatureBuilder() {
    }

    /**
     * @throws OperationNotAvailableException when the flight cannot be predicted before departure, or the
     *                                        model cannot encode its airports
     */
    public static Features build(ExternalFlightStatus status, Instant now, EvaluationSettings settings,
                                 WeatherLookup weather) {
        String flight = status.getFlightIata();
        Instant scheduled = status.getScheduledDeparture();
        if (scheduled == null) {
            throw new OperationNotAvailableException("The provider reports no scheduled departure for " + flight
                    + "; nothing to predict from");
        }
        if (!now.isBefore(scheduled)) {
            throw new OperationNotAvailableException(flight + " was scheduled to depart at " + scheduled + "; a "
                    + "prediction now would not be made before departure");
        }
        if (!"scheduled".equals(status.getFlightStatus()) || status.getActualDeparture() != null) {
            throw new OperationNotAvailableException(flight + " is '" + status.getFlightStatus() + "' according to the "
                    + "provider; only flights that have not departed can be predicted");
        }
        String origin = status.getDepartureIata();
        String destination = status.getArrivalIata();
        if (destination == null) {
            throw new OperationNotAvailableException("The provider reports no arrival airport for " + flight);
        }
        for (String airport : new String[]{origin, destination}) {
            if (!settings.modelAirports().contains(airport)) {
                throw new OperationNotAvailableException("The delay model has no encoding for airport " + airport
                        + " (it knows " + String.join(", ", new java.util.TreeSet<>(settings.modelAirports()))
                        + "); its prediction would not be meaningful");
            }
        }
        ReferenceAirport from = ReferenceAirports.find(origin).orElseThrow(() ->
                new OperationNotAvailableException("No reference coordinates for " + origin));
        ReferenceAirport to = ReferenceAirports.find(destination).orElseThrow(() ->
                new OperationNotAvailableException("No reference coordinates for " + destination));
        ZoneId providerZone = zone(status.getDepartureTimezone());
        ZoneId zone = providerZone != null ? providerZone : ZoneId.of(from.timezone());
        String zoneSource = providerZone != null ? "the provider's departure time zone" : "the reference time zone of "
                + origin + (status.getDepartureTimezone() == null ? " (the provider sent none)"
                : " (the provider's '" + status.getDepartureTimezone() + "' is not a known zone)");
        ZonedDateTime local = scheduled.atZone(zone);
        String scheduleNote = "Scheduled departure " + local.toLocalDateTime() + " in " + zone.getId() + ", from "
                + zoneSource;

        Map<String, Object> request = new LinkedHashMap<>();
        Map<String, Object> provenance = new LinkedHashMap<>();
        Map<String, Object> notes = new LinkedHashMap<>();
        int imputed = 0;
        request.put("flight_id", flight + "-" + status.getFlightDate());
        put(request, provenance, notes, "departure_hour", local.getHour(), SCHEDULE, scheduleNote);
        // Monday = 0 ... Sunday = 6, as in the training data generator (weekend = 5, 6).
        put(request, provenance, notes, "day_of_week", local.getDayOfWeek().getValue() - 1, SCHEDULE,
                scheduleNote + "; Monday = 0 as in the training data");
        put(request, provenance, notes, "month", local.getMonthValue(), SCHEDULE, scheduleNote);
        put(request, provenance, notes, "origin_airport", origin, SCHEDULE,
                "Departure airport in the provider's schedule");
        put(request, provenance, notes, "destination_airport", destination, SCHEDULE,
                "Arrival airport in the provider's schedule");
        put(request, provenance, notes, "route_distance_km",
                (double) Math.round(ReferenceAirports.greatCircleKm(from, to)), REFERENCE_DATA,
                "Great-circle distance between the reference coordinates of " + origin + " and " + destination);

        Optional<WeatherObservation> observed = weather == null ? Optional.empty() : weather.current(origin);
        if (observed.isPresent() && observed.get().observedAt() != null && !observed.get().observedAt().isAfter(now)) {
            put(request, provenance, notes, "weather_score", Math.max(0, Math.min(3, observed.get().score())),
                    OBSERVED_WEATHER, "Weather observed at " + origin + " at " + observed.get().observedAt()
                            + " (before the prediction)");
        } else {
            put(request, provenance, notes, "weather_score", MEDIAN_WEATHER_SCORE, IMPUTED_TRAINING_MEDIAN,
                    observed.isPresent()
                            ? "The weather observation at " + origin + " is not dated before the prediction; "
                            + "training median " + MEDIAN_WEATHER_SCORE + " used"
                            : "No weather observation at " + origin + " was available at prediction time; "
                            + "training median " + MEDIAN_WEATHER_SCORE + " used");
            imputed++;
        }
        put(request, provenance, notes, "crew_duty_hours", MEDIAN_CREW_DUTY_HOURS, IMPUTED_TRAINING_MEDIAN,
                "No real crew data: AeroSync has no crew roster or duty-time source for real flights; "
                        + "training median " + MEDIAN_CREW_DUTY_HOURS + " h used");
        put(request, provenance, notes, "historical_delay_rate", MEDIAN_HISTORICAL_DELAY_RATE,
                IMPUTED_TRAINING_MEDIAN, "No real route-history source: past delays of this route are not available; "
                        + "training median " + MEDIAN_HISTORICAL_DELAY_RATE + " used");
        put(request, provenance, notes, "aircraft_age", MEDIAN_AIRCRAFT_AGE, IMPUTED_TRAINING_MEDIAN,
                "Aircraft age unavailable: no source links the registration"
                        + (status.getAircraftRegistration() == null ? "" : " " + status.getAircraftRegistration())
                        + " to a build year; training median " + MEDIAN_AIRCRAFT_AGE + " years used");
        put(request, provenance, notes, "gate_turnaround_mins", MEDIAN_GATE_TURNAROUND_MINUTES,
                IMPUTED_TRAINING_MEDIAN, "Gate turnaround unavailable: no real gate or inbound-turnaround data; "
                        + "training median " + MEDIAN_GATE_TURNAROUND_MINUTES + " min used");
        imputed += 4;
        String type = status.getAircraftType();
        if (type != null && settings.modelAircraftTypes().contains(type)) {
            put(request, provenance, notes, "aircraft_type", type, PROVIDER, "Aircraft type reported by the provider");
        } else {
            put(request, provenance, notes, "aircraft_type", DEFAULT_AIRCRAFT_TYPE, IMPUTED_DEFAULT,
                    (type == null ? "The provider reported no aircraft type"
                            : "The provider's aircraft type " + type + " is not one the model was trained on ("
                            + String.join(", ", new java.util.TreeSet<>(settings.modelAircraftTypes())) + ")")
                            + "; fallback " + DEFAULT_AIRCRAFT_TYPE + " used");
            imputed++;
        }
        return new Features(java.util.Collections.unmodifiableMap(request),
                java.util.Collections.unmodifiableMap(provenance), java.util.Collections.unmodifiableMap(notes),
                imputed, scheduled, zone.getId());
    }

    private static void put(Map<String, Object> request, Map<String, Object> provenance, Map<String, Object> notes,
                            String name, Object value, String source, String note) {
        request.put(name, value);
        provenance.put(name, source);
        notes.put(name, note);
    }

    /** The provider's zone, or null when it sent none or one Java does not know. */
    private static ZoneId zone(String providerZone) {
        if (providerZone != null) {
            try {
                return ZoneId.of(providerZone);
            } catch (DateTimeException ignored) {
                // the caller falls back to the reference time zone
            }
        }
        return null;
    }
}
