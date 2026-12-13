package com.aerosync.evaluation;

import com.aerosync.datasource.DataSourceMode;
import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.exception.ExternalServiceException;
import com.aerosync.exception.OperationNotAvailableException;
import com.aerosync.flightstatus.FlightStatusFixture;
import com.aerosync.ingestion.aviationstack.AviationstackException;
import com.aerosync.model.PredictionEvaluation;
import com.aerosync.model.PredictionEvaluation.OutcomeStatus;
import com.aerosync.model.UserRole;
import com.aerosync.repository.PredictionEvaluationRepository;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import com.aerosync.testsupport.InMemoryRepository;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.aerosync.ingestion.AviationstackSamples.answer;
import static com.aerosync.ingestion.AviationstackSamples.departure;
import static com.aerosync.ingestion.AviationstackSamples.flight;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The evaluation workflow end to end over in-memory stores: pre-departure
 * prediction (leakage rules, provenance, model version, no fallback),
 * outcome reconciliation (delay definition, cancellations, missing labels,
 * plan limits, budget) and access rules.
 */
class EvaluationServiceTest {

    private static final LocalDate DAY = LocalDate.parse("2026-11-18");
    private static final AuthenticatedUser BOM_OPS = new AuthenticatedUser(UUID.randomUUID(), "bom.ops", "BOM ops",
            UserRole.OPERATIONS_CONTROLLER, AirportScope.of("BOM"));
    private static final AuthenticatedUser BOM_VIEWER = new AuthenticatedUser(UUID.randomUUID(), "bom.viewer",
            "BOM viewer", UserRole.OPERATIONS_VIEWER, AirportScope.of("BOM"));
    private static final AuthenticatedUser BLR_OPS = new AuthenticatedUser(UUID.randomUUID(), "blr.ops", "BLR ops",
            UserRole.OPERATIONS_CONTROLLER, AirportScope.of("BLR"));

    /** The deployed model, scripted. */
    static final class FakeModel extends EvaluationModelClient {
        int predictions;
        int infoCalls;
        double probability = 0.72;
        String version = "stacking_ensemble@0123456789abcdef";
        RuntimeException failure;
        RuntimeException infoFailure;
        Boolean weatherWasLive = false;
        Integer liveWeather;
        Map<String, Object> lastRequest;

        FakeModel() {
            super("http://127.0.0.1:9", Duration.ofSeconds(1));
        }

        @Override
        public ModelInfo modelInfo() {
            infoCalls++;
            if (infoFailure != null) {
                throw infoFailure;
            }
            return new ModelInfo("stacking_ensemble", version);
        }

        @Override
        public Prediction predict(Map<String, Object> request) {
            if (failure != null) {
                throw failure;
            }
            predictions++;
            lastRequest = request;
            return new Prediction(probability, "stacking_ensemble", weatherWasLive, liveWeather);
        }
    }

    /** One isolated evaluation set-up (JUnit allows a single constructor, so variants are built here). */
    static final class World {
        final FlightStatusFixture status;
        final FakeModel model = new FakeModel();
        final InMemoryRepository<PredictionEvaluation, UUID> rows =
                InMemoryRepository.of(PredictionEvaluation::getEvaluationId, e -> e.setEvaluationId(UUID.randomUUID()));
        final EvaluationService service;

        World(FlightStatusFixture status) {
            this.status = status;
            rows.query("findByFlightIataAndFlightDateAndDepartureIataAndModelVersion", (all, a) -> all.stream()
                    .filter(e -> e.getFlightIata().equals(a[0]) && e.getFlightDate().equals(a[1])
                            && e.getDepartureIata().equals(a[2]) && e.getModelVersion().equals(a[3])).findFirst());
            rows.query("findByFlightIataAndFlightDateAndDepartureIata", (all, a) -> all.stream()
                    .filter(e -> e.getFlightIata().equals(a[0]) && e.getFlightDate().equals(a[1])
                            && e.getDepartureIata().equals(a[2])).toList());
            rows.query("findByOutcomeStatusAndScheduledDepartureBeforeOrderByScheduledDepartureAsc", (all, a) ->
                    all.stream().filter(e -> e.getOutcomeStatus() == a[0]
                                    && e.getScheduledDeparture().isBefore((Instant) a[1]))
                            .sorted(Comparator.comparing(PredictionEvaluation::getScheduledDeparture)).toList());
            service = new EvaluationService(status.service, model, rows.as(PredictionEvaluationRepository.class),
                    EvaluationSettings.defaults(), airport -> Optional.empty(), status.clock);
        }

        PredictionEvaluation predictAI101() {
            status.provider.answer(scheduledAnswer());
            return service.predict("AI101", DAY, BOM_OPS).evaluation();
        }

        /** After the flight (04:05 UTC) plus the 2 h outcome delay. */
        void afterTheFlight() {
            status.clock.set(Instant.parse("2026-11-18T06:30:00Z"));
        }
    }

    private final World w = new World(new FlightStatusFixture());
    private final FlightStatusFixture status = w.status;
    private final FakeModel model = w.model;
    private final InMemoryRepository<PredictionEvaluation, UUID> rows = w.rows;
    private final EvaluationService service = w.service;

    private static String scheduledAnswer() {
        return answer(flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null));
    }

    private static String departedAnswer(String actualLocal, Integer providerDelay) {
        Map<String, Object> f = flight("AI101", "2026-11-18", "landed", "BOM", "DEL", "2026-11-18T09:35:00", actualLocal);
        departure(f).put("delay", providerDelay);
        return answer(f);
    }

    private PredictionEvaluation predictAI101() {
        return w.predictAI101();
    }

    private void afterTheFlight() {
        w.afterTheFlight();
    }

    // ── Prediction ──────────────────────────────────────────────────────────

    @Test
    void aPredictionIsRecordedBeforeDepartureWithItsInputsProvenanceAndModel() {
        PredictionEvaluation e = predictAI101();
        assertEquals("AI101", e.getFlightIata());
        assertEquals("BOM", e.getDepartureIata());
        assertEquals(Instant.parse("2026-11-18T04:05:00Z"), e.getScheduledDeparture());
        assertEquals(Instant.parse("2026-11-18T02:00:00Z"), e.getPredictedAt());
        assertTrue(e.getPredictedAt().isBefore(e.getScheduledDeparture()));
        assertEquals("stacking_ensemble@0123456789abcdef", e.getModelVersion());
        assertEquals(0.72, e.getDelayProbability());
        assertTrue(e.isPredictedDelayed());
        assertEquals(OutcomeStatus.PENDING, e.getOutcomeStatus());
        assertEquals("AVIATIONSTACK", e.getScheduleSource());
        assertEquals("scheduled", e.getStatusAtPrediction());
        assertEquals(model.lastRequest, e.getFeatures());
        assertEquals("SCHEDULE", e.getFeatureProvenance().get("departure_hour"));
        assertEquals(6, e.getImputedFeatureCount());
        assertEquals("bom.ops", e.getCreatedBy());
        assertNull(e.getActualDelayMinutes());
    }

    @Test
    void theFirstPredictionOfAFlightAndModelIsTheOneThatCounts() {
        PredictionEvaluation first = predictAI101();
        status.clock.advance(Duration.ofMinutes(30));
        model.probability = 0.1;
        EvaluationService.Created again = service.predict("AI101", DAY, BOM_OPS);
        assertTrue(again.alreadyExisted());
        assertEquals(first.getEvaluationId(), again.evaluation().getEvaluationId());
        assertEquals(0.72, again.evaluation().getDelayProbability(), "no cherry-picking a later answer");
        assertEquals(1, model.predictions);
        assertEquals(1, rows.rows().size());
    }

    @Test
    void viewersAndControllersOfOtherAirportsCannotRecord() {
        status.provider.answer(scheduledAnswer());
        assertThrows(AccessForbiddenException.class, () -> service.predict("AI101", DAY, BOM_VIEWER));
        assertThrows(AccessForbiddenException.class, () -> service.predict("AI101", DAY, BLR_OPS));
        assertEquals(0, model.predictions);
        assertTrue(rows.rows().isEmpty());
    }

    @Test
    void noPredictionAfterTheScheduledDeparture() {
        status.provider.answer(scheduledAnswer());
        status.clock.set(Instant.parse("2026-11-18T04:10:00Z"));
        assertThrows(OperationNotAvailableException.class, () -> service.predict("AI101", DAY, BOM_OPS));
        assertEquals(0, model.predictions, "the model is not even asked");
        assertTrue(rows.rows().isEmpty());
    }

    @Test
    void noPredictionOnceTheProviderReportsTheFlightUnderWay() {
        status.provider.answer(answer(flight("AI101", "2026-11-18", "active", "BOM", "DEL", "2026-11-18T09:35:00",
                "2026-11-18T07:20:00")));
        assertThrows(OperationNotAvailableException.class, () -> service.predict("AI101", DAY, BOM_OPS));
        assertEquals(0, model.predictions);
    }

    @Test
    void whenTheModelDoesNotAnswerNothingIsRecorded() {
        model.failure = new ExternalServiceException("model_unavailable", "down; no prediction was recorded", null);
        status.provider.answer(scheduledAnswer());
        assertThrows(ExternalServiceException.class, () -> service.predict("AI101", DAY, BOM_OPS));
        assertTrue(rows.rows().isEmpty());
    }

    @Test
    void whenTheModelServiceIsDownNoProviderRequestIsSpentAndNothingIsRecorded() {
        model.infoFailure = new ExternalServiceException("model_unavailable",
                "The model service did not answer (ConnectException); no prediction was recorded", null);
        status.provider.answer(scheduledAnswer());
        ExternalServiceException ex = assertThrows(ExternalServiceException.class,
                () -> service.predict("AI101", DAY, "BOM", BOM_OPS));
        assertEquals("model_unavailable", ex.code());
        assertTrue(status.provider.requests.isEmpty(), "Aviationstack was not asked");
        assertEquals(0, model.predictions);
        assertTrue(rows.rows().isEmpty());
    }

    @Test
    void theDepartureTimeZoneAndTheReasonForEachInputAreStored() {
        PredictionEvaluation e = predictAI101();
        assertEquals("Asia/Kolkata", e.getDepartureTimezone());
        assertEquals(e.getFeatureProvenance().keySet(), e.getFeatureNotes().keySet());
        assertTrue(((String) e.getFeatureNotes().get("crew_duty_hours")).startsWith("No real crew data"));
        assertEquals(Instant.parse("2026-11-18T04:05:00Z"), e.getScheduledDeparture(), "stored in UTC");
    }

    @Test
    void severalUpcomingInstancesMustBeChosenAndTheChosenOneIsRecorded() {
        // The real-time answer holds today's and tomorrow's AI101.
        status.provider.answer(answer(
                flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null),
                flight("AI101", "2026-11-19", "scheduled", "BOM", "DEL", "2026-11-19T09:35:00", null)));
        com.aerosync.exception.StateConflictException ambiguous = assertThrows(
                com.aerosync.exception.StateConflictException.class, () -> service.predict("AI101", null, BOM_OPS));
        assertEquals("ambiguous_flight", ambiguous.code());
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> options =
                (java.util.List<Map<String, Object>>) ambiguous.details().get("options");
        assertEquals(2, options.size());
        assertEquals("2026-11-18", options.get(0).get("flight_date"));
        assertEquals("2026-11-19", options.get(1).get("flight_date"));
        assertEquals("Asia/Kolkata", options.get(0).get("departure_timezone"));
        assertTrue(rows.rows().isEmpty(), "nothing recorded until one is chosen");
        assertEquals(0, model.predictions);

        PredictionEvaluation tomorrow = service.predict("AI101", LocalDate.parse("2026-11-19"), "BOM", BOM_OPS)
                .evaluation();
        assertEquals(LocalDate.parse("2026-11-19"), tomorrow.getFlightDate(), "the chosen date, not the next one");
        assertEquals(Instant.parse("2026-11-19T04:05:00Z"), tomorrow.getScheduledDeparture());
    }

    @Test
    void aMultiLegFlightNeedsTheDepartureAirport() {
        AuthenticatedUser both = new AuthenticatedUser(UUID.randomUUID(), "net.ops", "Network ops",
                UserRole.OPERATIONS_CONTROLLER, AirportScope.of("BOM", "DEL"));
        status.provider.answer(answer(
                flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null),
                flight("AI101", "2026-11-18", "scheduled", "DEL", "BLR", "2026-11-18T13:10:00", null)));
        com.aerosync.exception.StateConflictException ambiguous = assertThrows(
                com.aerosync.exception.StateConflictException.class, () -> service.predict("AI101", DAY, both));
        assertEquals("ambiguous_flight", ambiguous.code());

        PredictionEvaluation second = service.predict("AI101", DAY, "DEL", both).evaluation();
        assertEquals("DEL", second.getDepartureIata());
        assertEquals("BLR", second.getArrivalIata());
        assertEquals(1, rows.rows().size());
    }

    @Test
    void aFlightInstanceIsEvaluatedOnceEvenAfterTheModelChanges() {
        PredictionEvaluation first = predictAI101();
        model.version = "stacking_ensemble@fedcba9876543210";
        com.aerosync.exception.StateConflictException again = assertThrows(
                com.aerosync.exception.StateConflictException.class,
                () -> service.predict("AI101", DAY, "BOM", BOM_OPS));
        assertEquals("already_recorded", again.code());
        assertEquals(first.getEvaluationId().toString(), again.details().get("evaluation_id"));
        assertEquals(1, rows.rows().size());
        assertEquals(1, model.predictions);
    }

    @Test
    void aDepartureAirportThatIsNotAnIataCodeIsRejected() {
        assertThrows(com.aerosync.exception.InvalidRequestParameterException.class,
                () -> service.predict("AI101", DAY, "Mumbai", BOM_OPS));
        assertTrue(status.provider.requests.isEmpty());
    }

    @Test
    void liveWeatherUsedByTheModelServiceIsRecordedAsSuch() {
        model.weatherWasLive = true;
        model.liveWeather = 2;
        PredictionEvaluation e = predictAI101();
        assertEquals(2, e.getFeatures().get("weather_score"));
        assertEquals("ML_SERVICE_LIVE_WEATHER", e.getFeatureProvenance().get("weather_score"));
        assertTrue(((String) e.getFeatureNotes().get("weather_score")).startsWith("Live weather observed by the ML"));
        assertEquals(5, e.getImputedFeatureCount());
    }

    // ── Outcome ─────────────────────────────────────────────────────────────

    @Test
    void theOutcomeIsTheActualMinusTheScheduledDeparture() {
        PredictionEvaluation e = predictAI101();
        Map<String, Object> featuresBefore = Map.copyOf(e.getFeatures());
        afterTheFlight();
        status.provider.answer(departedAnswer("2026-11-18T10:02:00", 30));

        EvaluationService.ReconcileResult result = service.reconcile(5);

        assertEquals(1, result.labelled());
        assertEquals(OutcomeStatus.LABELLED, e.getOutcomeStatus());
        assertEquals(Instant.parse("2026-11-18T04:32:00Z"), e.getActualDeparture());
        assertEquals(27, e.getActualDelayMinutes());
        assertEquals(true, e.getActualDelayed());
        assertEquals(Integer.valueOf(30), e.getProviderDelayMinutes(), "kept for comparison, not used as the label");
        assertEquals("AVIATIONSTACK", e.getOutcomeSource());
        assertEquals(featuresBefore, e.getFeatures(), "the outcome never changes the prediction");
        assertEquals(0.72, e.getDelayProbability());
    }

    @Test
    void fifteenMinutesLateIsDelayedFourteenIsNot() {
        PredictionEvaluation e = predictAI101();
        afterTheFlight();
        status.provider.answer(departedAnswer("2026-11-18T09:50:00", null));
        service.reconcile(5);
        assertEquals(15, e.getActualDelayMinutes());
        assertEquals(true, e.getActualDelayed());

        World other = new World(new FlightStatusFixture());
        PredictionEvaluation f = other.predictAI101();
        other.afterTheFlight();
        other.status.provider.answer(departedAnswer("2026-11-18T09:49:00", null));
        other.service.reconcile(5);
        assertEquals(14, f.getActualDelayMinutes());
        assertEquals(false, f.getActualDelayed());
    }

    @Test
    void aCancelledFlightHasNoLabelAndIsNotScored() {
        PredictionEvaluation e = predictAI101();
        afterTheFlight();
        status.provider.answer(answer(flight("AI101", "2026-11-18", "cancelled", "BOM", "DEL", "2026-11-18T09:35:00",
                null)));
        service.reconcile(5);
        assertEquals(OutcomeStatus.CANCELLED, e.getOutcomeStatus());
        assertNull(e.getActualDelayed());
        EvaluationMetrics.Summary summary = service.summary(null, EvaluationMetrics.Inputs.ALL, AirportScope.unrestricted());
        assertEquals(0, summary.labelled());
        assertEquals(1, summary.cancelled());
        assertEquals(1, summary.missingLabels());
    }

    @Test
    void withoutAnActualDepartureTheOutcomeWaitsThenBecomesUnavailable() {
        PredictionEvaluation e = predictAI101();
        afterTheFlight();
        status.provider.answer(answer(flight("AI101", "2026-11-18", "landed", "BOM", "DEL", "2026-11-18T09:35:00",
                null)));
        service.reconcile(5);
        assertEquals(OutcomeStatus.PENDING, e.getOutcomeStatus());
        assertTrue(e.getOutcomeNote().contains("No actual departure reported yet"));
        assertNull(e.getActualDelayMinutes(), "never assumed on time");

        status.clock.set(Instant.parse("2026-11-19T16:30:00Z"));   // > 36 h after departure; still "yesterday"
        service.reconcile(5);
        assertEquals(OutcomeStatus.UNAVAILABLE, e.getOutcomeStatus());
        assertEquals(2, e.getOutcomeAttempts());
    }

    @Test
    void anOldFlightWithoutHistoricalAccessIsUnavailableWithoutARequest() {
        PredictionEvaluation e = predictAI101();
        int requests = status.provider.requests.size();
        status.clock.set(Instant.parse("2026-11-21T00:00:00Z"));
        service.reconcile(5);
        assertEquals(OutcomeStatus.UNAVAILABLE, e.getOutcomeStatus());
        assertTrue(e.getOutcomeNote().contains("AVIATIONSTACK_HISTORICAL_ENABLED"));
        assertEquals(requests, status.provider.requests.size());
    }

    @Test
    void aRetimedFlightIsMeasuredAgainstTheScheduleKnownAtPrediction() {
        PredictionEvaluation e = predictAI101();
        afterTheFlight();
        Map<String, Object> retimed = flight("AI101", "2026-11-18", "landed", "BOM", "DEL", "2026-11-18T10:00:00",
                "2026-11-18T10:05:00");
        status.provider.answer(answer(retimed));
        service.reconcile(5);
        assertEquals(Integer.valueOf(30), e.getActualDelayMinutes(), "09:35 planned, 10:05 actual");
        assertTrue(e.getOutcomeNote().contains("schedule known at prediction time"));
    }

    @Test
    void aProviderFailureStopsTheCycleAndLeavesOutcomesPending() {
        PredictionEvaluation e = predictAI101();
        afterTheFlight();
        status.provider.answer(new AviationstackException(AviationstackException.Kind.QUOTA_EXHAUSTED,
                "Aviationstack monthly request allowance is used up", 200, "usage_limit_reached", null, 1));
        EvaluationService.ReconcileResult result = service.reconcile(5);
        assertEquals(OutcomeStatus.PENDING, e.getOutcomeStatus());
        assertEquals(1, result.stillPending());
        assertTrue(result.notes().get(0).startsWith("Stopped:"));
    }

    @Test
    void nothingIsFetchedOutsideLiveAndHybridMode() {
        World synthetic = new World(new FlightStatusFixture(DataSourceMode.SYNTHETIC,
                FlightStatusFixture.settings(FlightStatusFixture.KEY, 5, false)));
        EvaluationService.ReconcileResult result = synthetic.service.reconcile(5);
        assertEquals(0, result.lookups());
        assertTrue(result.notes().get(0).contains("not available"));
        synthetic.status.provider.answer(scheduledAnswer());
        assertThrows(OperationNotAvailableException.class, () -> synthetic.service.predict("AI101", DAY, BOM_OPS));
        assertTrue(synthetic.status.provider.requests.isEmpty());
    }

    @Test
    void theListShowsOnlyFlightsAtTheCallersAirports() {
        predictAI101();
        assertEquals(1, service.list(BOM_VIEWER).size());
        assertTrue(service.list(BLR_OPS).isEmpty());
        assertEquals(1, service.summary(null, EvaluationMetrics.Inputs.ALL, BOM_VIEWER.scope()).predictions());
        assertFalse(service.summary(null, EvaluationMetrics.Inputs.ALL, BOM_VIEWER.scope()).sufficient());
        assertEquals(0, service.summary("another@version", EvaluationMetrics.Inputs.ALL, BOM_VIEWER.scope())
                .predictions());
        assertEquals(0, service.summary(null, EvaluationMetrics.Inputs.ALL, BLR_OPS.scope()).predictions(),
                "another airport's predictions are not counted");
    }

    @Test
    void reconcilingForOneAirportNeitherTouchesNorCountsAnotherAirportsPredictions() {
        PredictionEvaluation bom = predictAI101();
        status.clock.advance(Duration.ofSeconds(2));
        status.provider.answer(answer(flight("6E501", "2026-11-18", "scheduled", "BLR", "HYD", "2026-11-18T10:00:00",
                null)));
        PredictionEvaluation blr = service.predict("6E501", DAY, BLR_OPS).evaluation();
        status.clock.set(Instant.parse("2026-11-18T07:00:00Z"));
        int requestsBefore = status.provider.requests.size();
        Map<String, Object> landed = flight("6E501", "2026-11-18", "landed", "BLR", "HYD", "2026-11-18T10:00:00",
                "2026-11-18T10:05:00");
        status.provider.answer(answer(landed));

        EvaluationService.ReconcileResult result = service.reconcile(5, BLR_OPS.scope());

        assertEquals(1, result.due(), "only the BLR prediction is due for the BLR controller");
        assertEquals(1, result.lookups());
        assertEquals(1, result.labelled());
        assertEquals(requestsBefore + 1, status.provider.requests.size());
        assertTrue(status.provider.requests.get(requestsBefore).contains("6E501"), status.provider.requests.toString());
        assertEquals(OutcomeStatus.LABELLED, blr.getOutcomeStatus());
        assertEquals(OutcomeStatus.PENDING, bom.getOutcomeStatus(), "BOM's prediction is left alone");
        assertEquals(0, bom.getOutcomeAttempts());
    }
}
