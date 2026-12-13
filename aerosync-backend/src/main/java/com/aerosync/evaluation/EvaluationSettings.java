package com.aerosync.evaluation;

import java.time.Duration;
import java.util.Set;

/**
 * Real-world evaluation of the delay model ({@code aerosync.evaluation.*}).
 *
 * @param delayThresholdMinutes   a flight counts as delayed when it departed at least this late (default 15,
 *                                the usual on-time-performance threshold)
 * @param decisionThreshold       probability from which the model's answer counts as "delayed" (the ML
 *                                service's own {@code predicted_delayed} uses 0.5)
 * @param minLabelsForMetrics     no rates (accuracy, precision, recall, F1, Brier) below this many labelled flights
 * @param minPerClassForAuc       ROC-AUC needs at least this many delayed and this many on-time flights
 * @param outcomeDelay            an outcome is looked up this long after the scheduled departure
 * @param outcomeGiveUp           after this long without an actual departure the outcome is UNAVAILABLE
 * @param maxLookupsPerCycle      provider lookups one reconciliation cycle may make
 * @param modelAirports           airports the deployed model can encode (its training airports)
 * @param modelAircraftTypes      aircraft types the deployed model can encode
 */
public record EvaluationSettings(boolean enabled, int delayThresholdMinutes, double decisionThreshold,
                                 int minLabelsForMetrics, int minPerClassForAuc, Duration outcomeDelay,
                                 Duration outcomeGiveUp, int maxLookupsPerCycle, Set<String> modelAirports,
                                 Set<String> modelAircraftTypes) {

    /** {@code AIRPORT_MAP} of aerosync-ml/main.py (the model's training airports). */
    public static final Set<String> DEFAULT_MODEL_AIRPORTS =
            Set.of("BOM", "DEL", "BLR", "HYD", "CCU", "MAA", "AMD", "GOI", "PNQ");
    /** {@code AIRCRAFT_MAP} of aerosync-ml/main.py. */
    public static final Set<String> DEFAULT_MODEL_AIRCRAFT_TYPES = Set.of("A320", "B737", "A321", "ATR72", "B777");

    public EvaluationSettings {
        if (delayThresholdMinutes < 1) {
            throw new IllegalArgumentException("aerosync.evaluation.delay-threshold-minutes must be at least 1");
        }
        if (decisionThreshold <= 0 || decisionThreshold >= 1) {
            throw new IllegalArgumentException("aerosync.evaluation.decision-threshold must be between 0 and 1");
        }
        if (minLabelsForMetrics < 1 || minPerClassForAuc < 1) {
            throw new IllegalArgumentException("aerosync.evaluation minimum sample sizes must be at least 1");
        }
        modelAirports = Set.copyOf(modelAirports);
        modelAircraftTypes = Set.copyOf(modelAircraftTypes);
    }

    public static EvaluationSettings defaults() {
        return new EvaluationSettings(true, 15, 0.5, 30, 5, Duration.ofHours(2), Duration.ofHours(36), 5,
                DEFAULT_MODEL_AIRPORTS, DEFAULT_MODEL_AIRCRAFT_TYPES);
    }
}
