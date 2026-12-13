package com.aerosync.evaluation;

import com.aerosync.datasource.DataSources;
import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.exception.ExternalServiceException;
import com.aerosync.exception.OperationNotAvailableException;
import com.aerosync.exception.StateConflictException;
import com.aerosync.flightstatus.FlightStatusService;
import com.aerosync.model.ExternalFlightStatus;
import com.aerosync.model.PredictionEvaluation;
import com.aerosync.model.PredictionEvaluation.OutcomeStatus;
import com.aerosync.repository.PredictionEvaluationRepository;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Real-world evaluation of the deployed delay model, kept apart from its
 * training data.
 *
 * <ol>
 *   <li><b>Predict</b> ({@link #predict}): the flight's pre-departure status
 *       is fetched from Aviationstack; inputs are built from pre-departure
 *       information only ({@link EvaluationFeatureBuilder}); the deployed
 *       model is asked without any fallback; the probability is stored with
 *       its time, model version, inputs and their provenance. The database
 *       refuses a prediction made at or after the scheduled departure.</li>
 *   <li><b>Outcome</b> ({@link #reconcile}): after the flight, the actual
 *       departure is fetched; actual delay = actual departure − scheduled
 *       departure known at prediction time; delayed when at least
 *       {@code delay-threshold-minutes} (default 15). Cancelled flights and
 *       flights without a reported actual departure get no label.</li>
 *   <li><b>Compare</b> ({@link #summary}): {@link EvaluationMetrics}.</li>
 * </ol>
 */
public class EvaluationService {

    /** Result of a prediction request. */
    public record Created(PredictionEvaluation evaluation, boolean alreadyExisted) {
    }

    /** Result of one outcome reconciliation. */
    public record ReconcileResult(int due, int lookups, int labelled, int cancelled, int unavailable,
                                  int stillPending, List<String> notes) {
    }

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);

    private final FlightStatusService flightStatus;
    private final EvaluationModelClient model;
    private final PredictionEvaluationRepository evaluations;
    private final EvaluationSettings settings;
    private final EvaluationFeatureBuilder.WeatherLookup weather;
    private final Clock clock;

    public EvaluationService(FlightStatusService flightStatus, EvaluationModelClient model,
                             PredictionEvaluationRepository evaluations, EvaluationSettings settings,
                             EvaluationFeatureBuilder.WeatherLookup weather, Clock clock) {
        this.flightStatus = flightStatus;
        this.model = model;
        this.evaluations = evaluations;
        this.settings = settings;
        this.weather = weather;
        this.clock = clock;
    }

    public EvaluationSettings settings() {
        return settings;
    }

    /** As {@link #predict(String, LocalDate, String, AuthenticatedUser)} without naming the departure airport. */
    public Created predict(String flightIata, LocalDate date, AuthenticatedUser user) {
        return predict(flightIata, date, null, user);
    }

    /**
     * Records a pre-departure prediction of exactly one flight instance: flight number, service date and departure
     * airport. When the lookup returns more than one upcoming instance that matches what was given, nothing is
     * recorded and the caller must choose ({@code ambiguous_flight}, with the options). One prediction is kept per
     * flight instance: asking again returns the recorded one.
     *
     * <p>The model service is checked first, so that when it is down no Aviationstack request is spent and nothing
     * is stored.</p>
     */
    public Created predict(String flightIata, LocalDate date, String departureIata, AuthenticatedUser user) {
        if (!user.canOperate()) {
            throw new AccessForbiddenException("Only operations roles can record evaluation predictions");
        }
        requireEnabled();
        String departure = airport(departureIata);
        // Cheapest checks first: no Aviationstack request is spent when the provider cannot be used at all or the
        // model service is down (a prediction could not be recorded anyway).
        flightStatus.requireProvider();
        EvaluationModelClient.ModelInfo info = model.modelInfo();
        FlightStatusService.Lookup lookup = flightStatus.lookup(flightIata, date, true);
        Instant now = clock.instant();
        List<ExternalFlightStatus> visible = lookup.records().stream()
                .filter(r -> user.scope().canView(r.getDepartureIata(), r.getArrivalIata()))
                .toList();
        if (!lookup.records().isEmpty() && visible.isEmpty()) {
            throw new AccessForbiddenException("Flight " + lookup.flightIata()
                    + " does not depart from or arrive at one of your authorized airports");
        }
        String what = lookup.flightIata() + (date == null ? "" : " on " + date)
                + (departure == null ? "" : " from " + departure);
        List<ExternalFlightStatus> candidates = visible.stream()
                .filter(r -> departure == null || departure.equals(r.getDepartureIata()))
                .filter(r -> r.getScheduledDeparture() != null && r.getScheduledDeparture().isAfter(now))
                .sorted(Comparator.comparing(ExternalFlightStatus::getScheduledDeparture))
                .toList();
        if (candidates.isEmpty()) {
            throw new OperationNotAvailableException("No upcoming departure of " + what
                    + " is known; predictions are only made before departure");
        }
        if (candidates.size() > 1) {
            List<Map<String, Object>> options = candidates.stream().map(EvaluationService::option).toList();
            throw new StateConflictException("ambiguous_flight", candidates.size() + " upcoming departures of " + what
                    + " were returned; choose the flight date and departure airport", Map.of("options", options));
        }
        ExternalFlightStatus next = candidates.get(0);
        List<PredictionEvaluation> recorded = evaluations.findByFlightIataAndFlightDateAndDepartureIata(
                next.getFlightIata(), next.getFlightDate(), next.getDepartureIata());
        Optional<PredictionEvaluation> sameModel = recorded.stream()
                .filter(e -> info.version().equals(e.getModelVersion())).findFirst();
        if (sameModel.isPresent()) {
            return new Created(sameModel.get(), true);
        }
        if (!recorded.isEmpty()) {
            PredictionEvaluation other = recorded.get(0);
            throw new StateConflictException("already_recorded", "A prediction of " + next.getFlightIata() + " on "
                    + next.getFlightDate() + " from " + next.getDepartureIata() + " is already recorded (model "
                    + other.getModelVersion() + "); a flight is evaluated once",
                    Map.of("evaluation_id", other.getEvaluationId().toString()));
        }
        EvaluationFeatureBuilder.Features features = EvaluationFeatureBuilder.build(next, now, settings, weather);
        EvaluationModelClient.Prediction prediction = model.predict(features.request());
        Instant predictedAt = clock.instant();
        if (!predictedAt.isBefore(features.scheduledDeparture())) {
            throw new OperationNotAvailableException("The scheduled departure passed while the model was asked; "
                    + "the prediction was not recorded");
        }
        Map<String, Object> inputs = new LinkedHashMap<>(features.request());
        Map<String, Object> provenance = new LinkedHashMap<>(features.provenance());
        Map<String, Object> notes = new LinkedHashMap<>(features.notes());
        int imputed = features.imputedCount();
        if (Boolean.TRUE.equals(prediction.weatherWasLive()) && prediction.liveWeatherScore() != null) {
            // The ML service replaced the weather input with its own live observation (still pre-departure).
            if (EvaluationFeatureBuilder.IMPUTED_TRAINING_MEDIAN.equals(provenance.get("weather_score"))) {
                imputed--;
            }
            inputs.put("weather_score", prediction.liveWeatherScore());
            provenance.put("weather_score", "ML_SERVICE_LIVE_WEATHER");
            notes.put("weather_score", "Live weather observed by the ML service when the prediction was made "
                    + "(replaces the value AeroSync sent)");
        }
        PredictionEvaluation evaluation = PredictionEvaluation.builder()
                .flightIata(next.getFlightIata())
                .flightDate(next.getFlightDate())
                .departureIata(next.getDepartureIata())
                .arrivalIata(next.getArrivalIata())
                .scheduledDeparture(features.scheduledDeparture())
                .predictedAt(predictedAt)
                .modelName(prediction.modelUsed())
                .modelVersion(info.version())
                .delayProbability(prediction.delayProbability())
                .decisionThreshold(settings.decisionThreshold())
                .predictedDelayed(prediction.delayProbability() >= settings.decisionThreshold())
                .features(inputs)
                .featureProvenance(provenance)
                .featureNotes(notes)
                .departureTimezone(features.departureTimezone())
                .imputedFeatureCount(imputed)
                .scheduleSource(next.getDataSource())
                .scheduleRetrievedAt(next.getRetrievedAt())
                .statusAtPrediction(next.getFlightStatus())
                .outcomeStatus(OutcomeStatus.PENDING)
                .delayThresholdMinutes(settings.delayThresholdMinutes())
                .outcomeAttempts(0)
                .createdBy(user.username())
                .createdAt(predictedAt)
                .updatedAt(predictedAt)
                .build();
        try {
            PredictionEvaluation saved = evaluations.save(evaluation);
            log.info("event=evaluation_prediction flight={} date={} model_version={} probability={} imputed={}",
                    saved.getFlightIata(), saved.getFlightDate(), saved.getModelVersion(),
                    String.format(java.util.Locale.ROOT, "%.3f", saved.getDelayProbability()), imputed);
            return new Created(saved, false);
        } catch (DataIntegrityViolationException ex) {
            // A concurrent request recorded the same prediction first: that one counts.
            return evaluations.findByFlightIataAndFlightDateAndDepartureIataAndModelVersion(next.getFlightIata(),
                            next.getFlightDate(), next.getDepartureIata(), info.version())
                    .map(e -> new Created(e, true))
                    .orElseThrow(() -> ex);
        }
    }

    /**
     * Fetches the outcome of predictions whose flight should have left (at
     * most {@code maxLookups} provider lookups; flights sharing a number and
     * date share one lookup).
     */
    public ReconcileResult reconcile(int maxLookups) {
        return reconcile(maxLookups, AirportScope.unrestricted());
    }

    /** As {@link #reconcile(int)}, limited to (and counting only) predictions of flights the scope can see. */
    public ReconcileResult reconcile(int maxLookups, AirportScope scope) {
        List<String> notes = new ArrayList<>();
        if (!settings.enabled()) {
            return new ReconcileResult(0, 0, 0, 0, 0, 0, List.of("Evaluation is switched off"));
        }
        if (!flightStatus.providerAvailable()) {
            return new ReconcileResult(0, 0, 0, 0, 0, 0,
                    List.of("Aviationstack is not available (data mode, switch or API key): outcomes cannot be fetched"));
        }
        Instant now = clock.instant();
        List<PredictionEvaluation> due = evaluations
                .findByOutcomeStatusAndScheduledDepartureBeforeOrderByScheduledDepartureAsc(OutcomeStatus.PENDING,
                        now.minus(settings.outcomeDelay())).stream()
                .filter(e -> scope.canView(e.getDepartureIata(), e.getArrivalIata()))
                .toList();
        Map<String, List<PredictionEvaluation>> byFlight = new LinkedHashMap<>();
        for (PredictionEvaluation e : due) {
            byFlight.computeIfAbsent(e.getFlightIata() + "|" + e.getFlightDate(), k -> new ArrayList<>()).add(e);
        }
        int lookups = 0;
        int labelled = 0;
        int cancelled = 0;
        int unavailable = 0;
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        for (List<PredictionEvaluation> group : byFlight.values()) {
            PredictionEvaluation first = group.get(0);
            if (first.getFlightDate().isBefore(today.minusDays(1)) && !flightStatus.settings().historicalEnabled()) {
                for (PredictionEvaluation e : group) {
                    close(e, OutcomeStatus.UNAVAILABLE, "The flight is no longer returned by the real-time endpoint "
                            + "and historical lookups are off (AVIATIONSTACK_HISTORICAL_ENABLED)", now);
                    unavailable++;
                }
                continue;
            }
            if (lookups >= maxLookups) {
                notes.add("Lookup limit of " + maxLookups + " reached; the rest waits for the next cycle");
                break;
            }
            FlightStatusService.Lookup lookup;
            try {
                lookups++;
                lookup = flightStatus.lookup(first.getFlightIata(), first.getFlightDate(), true);
            } catch (ExternalServiceException ex) {
                notes.add("Stopped: " + ex.getMessage());
                break;
            } catch (OperationNotAvailableException ex) {
                notes.add(ex.getMessage());
                break;
            }
            for (PredictionEvaluation e : group) {
                ExternalFlightStatus record = lookup.records().stream()
                        .filter(r -> r.getDepartureIata().equals(e.getDepartureIata())
                                && r.getFlightDate().equals(e.getFlightDate()))
                        .findFirst().orElse(null);
                switch (applyOutcome(e, record, now)) {
                    case LABELLED -> labelled++;
                    case CANCELLED -> cancelled++;
                    case UNAVAILABLE -> unavailable++;
                    default -> { }
                }
            }
        }
        int stillPending = (int) due.stream().filter(e -> e.getOutcomeStatus() == OutcomeStatus.PENDING).count();
        if (due.isEmpty()) {
            notes.add("No prediction is waiting for its outcome");
        }
        log.info("event=evaluation_reconcile due={} lookups={} labelled={} cancelled={} unavailable={} pending={}",
                due.size(), lookups, labelled, cancelled, unavailable, stillPending);
        return new ReconcileResult(due.size(), lookups, labelled, cancelled, unavailable, stillPending,
                List.copyOf(notes));
    }

    /** Applies what the provider reports to one pending evaluation; returns its new outcome status. */
    OutcomeStatus applyOutcome(PredictionEvaluation e, ExternalFlightStatus record, Instant now) {
        e.setOutcomeAttempts(e.getOutcomeAttempts() + 1);
        boolean givenUp = now.isAfter(e.getScheduledDeparture().plus(settings.outcomeGiveUp()));
        if (record == null) {
            if (givenUp) {
                return close(e, OutcomeStatus.UNAVAILABLE, "The provider did not return the flight", now);
            }
            return keepPending(e, "Not returned by the provider yet", now);
        }
        if ("cancelled".equals(record.getFlightStatus())) {
            e.setOutcomeSource(record.getDataSource());
            e.setOutcomeRetrievedAt(record.getRetrievedAt());
            return close(e, OutcomeStatus.CANCELLED, "Cancelled: no departure delay exists", now);
        }
        if (record.getActualDeparture() != null) {
            long minutes = Duration.between(e.getScheduledDeparture(), record.getActualDeparture()).toMinutes();
            e.setActualDeparture(record.getActualDeparture());
            e.setActualDelayMinutes((int) minutes);
            e.setActualDelayed(minutes >= e.getDelayThresholdMinutes());
            e.setProviderDelayMinutes(record.getDepartureDelayMinutes());
            e.setOutcomeSource(record.getDataSource());
            e.setOutcomeRetrievedAt(record.getRetrievedAt());
            String note = null;
            if (record.getScheduledDeparture() != null && !record.getScheduledDeparture().equals(e.getScheduledDeparture())) {
                note = "The provider's scheduled departure changed after the prediction; the delay is measured "
                        + "against the schedule known at prediction time";
            }
            return close(e, OutcomeStatus.LABELLED, note, now);
        }
        if (givenUp) {
            return close(e, OutcomeStatus.UNAVAILABLE, "No actual departure reported (status '"
                    + record.getFlightStatus() + "')", now);
        }
        return keepPending(e, "No actual departure reported yet (status '" + record.getFlightStatus() + "')", now);
    }

    private OutcomeStatus close(PredictionEvaluation e, OutcomeStatus status, String note, Instant now) {
        e.setOutcomeStatus(status);
        e.setOutcomeNote(note);
        e.setUpdatedAt(now);
        evaluations.save(e);
        return status;
    }

    private OutcomeStatus keepPending(PredictionEvaluation e, String note, Instant now) {
        e.setOutcomeNote(note);
        e.setUpdatedAt(now);
        evaluations.save(e);
        return OutcomeStatus.PENDING;
    }

    /** The most recent evaluations of flights at the caller's airports. */
    public List<PredictionEvaluation> list(AuthenticatedUser user) {
        // Filtered before the limit, so other airports' volume cannot push this airport's predictions out.
        return evaluations.findAll().stream()
                .filter(e -> user.scope().canView(e.getDepartureIata(), e.getArrivalIata()))
                .sorted(Comparator.comparing(PredictionEvaluation::getPredictedAt).reversed())
                .limit(500)
                .toList();
    }

    /**
     * Aggregate metrics over the predictions of flights the scope can see (departing from or arriving at one of its
     * airports), optionally of one model version and restricted to fully observed or imputed inputs.
     */
    public EvaluationMetrics.Summary summary(String modelVersion, EvaluationMetrics.Inputs inputs, AirportScope scope) {
        List<PredictionEvaluation> all = evaluations.findAll().stream()
                .filter(e -> scope.canView(e.getDepartureIata(), e.getArrivalIata()))
                .filter(e -> modelVersion == null || modelVersion.isBlank() || modelVersion.equals(e.getModelVersion()))
                .toList();
        return EvaluationMetrics.summarize(all, settings, inputs);
    }

    private static Map<String, Object> option(ExternalFlightStatus r) {
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("flight_iata", r.getFlightIata());
        option.put("flight_date", r.getFlightDate().toString());
        option.put("departure_iata", r.getDepartureIata());
        if (r.getArrivalIata() != null) {
            option.put("arrival_iata", r.getArrivalIata());
        }
        option.put("scheduled_departure", r.getScheduledDeparture().toString());
        if (r.getDepartureTimezone() != null) {
            option.put("departure_timezone", r.getDepartureTimezone());
        }
        return option;
    }

    private static String airport(String iata) {
        if (iata == null || iata.isBlank()) {
            return null;
        }
        String value = iata.trim().toUpperCase(java.util.Locale.ROOT);
        if (!value.matches("[A-Z]{3}")) {
            throw new com.aerosync.exception.InvalidRequestParameterException(
                    "departure_iata must be a three-letter IATA airport code");
        }
        return value;
    }

    private void requireEnabled() {
        if (!settings.enabled()) {
            throw new OperationNotAvailableException("Real-world evaluation is switched off (AEROSYNC_EVALUATION_ENABLED)");
        }
    }

    /** Source tag of predictions' schedules and outcomes. */
    public static String source() {
        return DataSources.AVIATIONSTACK;
    }
}
