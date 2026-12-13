package com.aerosync.dto.evaluation;

import com.aerosync.model.PredictionEvaluation;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

/** One real-world evaluation: the pre-departure prediction and, once known, the actual outcome. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EvaluationDto(String evaluationId, String flightIata, LocalDate flightDate, String departureIata,
                            String arrivalIata, Instant scheduledDeparture, Instant predictedAt, String modelName,
                            String modelVersion, double delayProbability, double decisionThreshold,
                            boolean predictedDelayed, Map<String, Object> features,
                            Map<String, Object> featureProvenance, Map<String, Object> featureNotes,
                            String departureTimezone, int imputedFeatureCount, String scheduleSource,
                            Instant scheduleRetrievedAt, String outcomeStatus, Instant actualDeparture,
                            Integer actualDelayMinutes, Boolean actualDelayed, int delayThresholdMinutes,
                            Integer providerDelayMinutes, String outcomeSource, Instant outcomeRetrievedAt,
                            int outcomeAttempts, String outcomeNote, String createdBy) {

    public static EvaluationDto of(PredictionEvaluation e) {
        return new EvaluationDto(e.getEvaluationId().toString(), e.getFlightIata(), e.getFlightDate(),
                e.getDepartureIata(), e.getArrivalIata(), e.getScheduledDeparture(), e.getPredictedAt(),
                e.getModelName(), e.getModelVersion(), e.getDelayProbability(), e.getDecisionThreshold(),
                e.isPredictedDelayed(), e.getFeatures(), e.getFeatureProvenance(), e.getFeatureNotes(),
                e.getDepartureTimezone(), e.getImputedFeatureCount(),
                e.getScheduleSource(), e.getScheduleRetrievedAt(), e.getOutcomeStatus().name(),
                e.getActualDeparture(), e.getActualDelayMinutes(), e.getActualDelayed(), e.getDelayThresholdMinutes(),
                e.getProviderDelayMinutes(), e.getOutcomeSource(), e.getOutcomeRetrievedAt(), e.getOutcomeAttempts(),
                e.getOutcomeNote(), e.getCreatedBy());
    }
}
