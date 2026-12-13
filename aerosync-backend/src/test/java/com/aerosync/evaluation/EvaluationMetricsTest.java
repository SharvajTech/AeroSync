package com.aerosync.evaluation;

import com.aerosync.model.PredictionEvaluation;
import com.aerosync.model.PredictionEvaluation.OutcomeStatus;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real-world metrics: computed correctly, and withheld when the labels do not support them. */
class EvaluationMetricsTest {

    private static EvaluationSettings settings(int minLabels, int minPerClass) {
        return new EvaluationSettings(true, 15, 0.5, minLabels, minPerClass, Duration.ofHours(2), Duration.ofHours(36), 5,
                EvaluationSettings.DEFAULT_MODEL_AIRPORTS, Set.of("A320"));
    }

    private static PredictionEvaluation labelled(double probability, boolean delayed) {
        return PredictionEvaluation.builder().modelVersion("m@1").delayProbability(probability)
                .outcomeStatus(OutcomeStatus.LABELLED).actualDelayed(delayed).imputedFeatureCount(4).build();
    }

    private static PredictionEvaluation unlabelled(OutcomeStatus status) {
        return PredictionEvaluation.builder().modelVersion("m@1").delayProbability(0.9).outcomeStatus(status).build();
    }

    @Test
    void tooFewLabelsGiveCountsButNoRates() {
        List<PredictionEvaluation> evaluations = List.of(labelled(0.9, true), labelled(0.2, false), labelled(0.8, true),
                unlabelled(OutcomeStatus.PENDING));
        EvaluationMetrics.Summary summary = EvaluationMetrics.summarize(evaluations, settings(30, 5));
        assertFalse(summary.sufficient());
        assertEquals(3, summary.labelled());
        assertEquals(1, summary.pending());
        assertEquals(2, summary.confusion().truePositive());
        assertNull(summary.accuracy(), "3 perfect predictions are not a 100 % accuracy");
        assertNull(summary.precision());
        assertNull(summary.rocAuc());
        assertNull(summary.brierScore());
        assertTrue(summary.notes().get(0).contains("at least 30"));
    }

    @Test
    void ratesFollowTheConfusionMatrix() {
        List<PredictionEvaluation> evaluations = new ArrayList<>();
        // tp 3, fp 1, tn 4, fn 2
        evaluations.add(labelled(0.9, true));
        evaluations.add(labelled(0.8, true));
        evaluations.add(labelled(0.6, true));
        evaluations.add(labelled(0.7, false));
        evaluations.add(labelled(0.1, false));
        evaluations.add(labelled(0.2, false));
        evaluations.add(labelled(0.3, false));
        evaluations.add(labelled(0.4, false));
        evaluations.add(labelled(0.45, true));
        evaluations.add(labelled(0.35, true));
        evaluations.add(unlabelled(OutcomeStatus.CANCELLED));
        evaluations.add(unlabelled(OutcomeStatus.UNAVAILABLE));
        EvaluationMetrics.Summary s = EvaluationMetrics.summarize(evaluations, settings(10, 2));

        assertTrue(s.sufficient());
        assertEquals(new EvaluationMetrics.ConfusionMatrix(3, 1, 4, 2), s.confusion());
        assertEquals(0.7, s.accuracy(), 1e-9);
        assertEquals(0.75, s.precision(), 1e-9);
        assertEquals(0.6, s.recall(), 1e-9);
        assertEquals(2 * 0.75 * 0.6 / 1.35, s.f1(), 1e-9);
        assertEquals(0.5, s.baseRate(), 1e-9);
        assertEquals(2, s.missingLabels());
        assertEquals(12, s.predictions());
        assertEquals(10, s.withImputedInputs());
        assertTrue(s.regressionMetrics().startsWith("Not applicable"));
        // Positives 0.9, 0.8, 0.6, 0.45, 0.35 against negatives 0.7, 0.4, 0.3, 0.2, 0.1:
        // pairs ranked correctly = 5 + 5 + 4 + 4 + 3 = 21 of 25.
        assertEquals(0.84, s.rocAuc(), 1e-9);
        double brier = (0.01 + 0.04 + 0.16 + 0.49 + 0.01 + 0.04 + 0.09 + 0.16 + 0.3025 + 0.4225) / 10;
        assertEquals(brier, s.brierScore(), 1e-9);
    }

    @Test
    void undefinedRatesAreNullNotZero() {
        List<PredictionEvaluation> evaluations = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            evaluations.add(labelled(0.1, i < 3));
        }
        EvaluationMetrics.Summary s = EvaluationMetrics.summarize(evaluations, settings(10, 5));
        assertNull(s.precision(), "the model never predicted a delay");
        assertNull(s.f1());
        assertEquals(0.0, s.recall());
        assertNull(s.rocAuc(), "only 3 delayed flights");
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("Precision is undefined")));
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("ROC-AUC needs")));
    }

    @Test
    void tiedProbabilitiesCountHalf() {
        List<PredictionEvaluation> evaluations = List.of(labelled(0.5, true), labelled(0.5, false));
        assertEquals(0.5, EvaluationMetrics.rocAuc(evaluations), 1e-9);
    }

    @Test
    void mixedModelVersionsAreFlagged() {
        PredictionEvaluation other = labelled(0.4, false);
        other.setModelVersion("m@2");
        EvaluationMetrics.Summary s = EvaluationMetrics.summarize(List.of(labelled(0.9, true), other), settings(1, 1));
        assertEquals(List.of("m@1", "m@2"), s.modelVersions());
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("2 model versions")));
    }

    private static PredictionEvaluation labelled(double probability, boolean delayed, int imputed) {
        PredictionEvaluation e = labelled(probability, delayed);
        e.setImputedFeatureCount(imputed);
        return e;
    }

    @Test
    void unlabelledFlightsNeverEnterTheConfusionMatrix() {
        List<PredictionEvaluation> evaluations = List.of(labelled(0.9, true), labelled(0.2, false),
                unlabelled(OutcomeStatus.PENDING), unlabelled(OutcomeStatus.CANCELLED),
                unlabelled(OutcomeStatus.UNAVAILABLE),
                // labelled status but no outcome value: treated as missing, never as on time
                PredictionEvaluation.builder().modelVersion("m@1").delayProbability(0.1)
                        .outcomeStatus(OutcomeStatus.LABELLED).build());
        EvaluationMetrics.Summary s = EvaluationMetrics.summarize(evaluations, settings(1, 1));
        EvaluationMetrics.ConfusionMatrix m = s.confusion();
        assertEquals(2, m.truePositive() + m.falsePositive() + m.trueNegative() + m.falseNegative());
        assertEquals(s.labelled(), m.truePositive() + m.falsePositive() + m.trueNegative() + m.falseNegative());
        assertEquals(1, s.pending());
        assertEquals(3, s.missingLabels());
    }

    @Test
    void rocAucIsWithheldUnlessBothClassesArePresent() {
        List<PredictionEvaluation> allDelayed = List.of(labelled(0.9, true), labelled(0.6, true), labelled(0.3, true));
        EvaluationMetrics.Summary s = EvaluationMetrics.summarize(allDelayed, settings(3, 1));
        assertTrue(s.sufficient());
        assertNull(s.rocAuc());
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("ROC-AUC is undefined: every labelled flight is delayed")));

        List<PredictionEvaluation> allOnTime = List.of(labelled(0.1, false), labelled(0.6, false), labelled(0.3, false));
        EvaluationMetrics.Summary t = EvaluationMetrics.summarize(allOnTime, settings(3, 1));
        assertNull(t.rocAuc());
        assertTrue(t.notes().stream().anyMatch(n -> n.contains("every labelled flight is on time")));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> EvaluationMetrics.rocAuc(allOnTime));
    }

    @Test
    void observedAndImputedInputPredictionsAreCountedApartAndCanBeScoredApart() {
        List<PredictionEvaluation> evaluations = new ArrayList<>();
        evaluations.add(labelled(0.9, true, 0));
        evaluations.add(labelled(0.2, false, 0));
        evaluations.add(labelled(0.8, false, 5));
        evaluations.add(labelled(0.7, true, 4));
        evaluations.add(labelled(0.1, false, 6));
        PredictionEvaluation pending = unlabelled(OutcomeStatus.PENDING);
        pending.setImputedFeatureCount(4);
        evaluations.add(pending);

        EvaluationMetrics.Summary all = EvaluationMetrics.summarize(evaluations, settings(2, 1));
        assertEquals("ALL", all.inputs());
        EvaluationMetrics.GroupCount observed = all.groups().get(1);
        EvaluationMetrics.GroupCount imputed = all.groups().get(2);
        assertEquals("OBSERVED_ONLY", observed.inputs());
        assertEquals(2, observed.predictions());
        assertEquals(2, observed.labelled());
        assertEquals(1, observed.delayed());
        assertEquals(1, observed.onTime());
        assertEquals("WITH_IMPUTED", imputed.inputs());
        assertEquals(4, imputed.predictions());
        assertEquals(3, imputed.labelled());
        assertEquals(1, imputed.pending());
        assertEquals(6, all.groups().get(0).predictions());

        EvaluationMetrics.Summary onlyObserved = EvaluationMetrics.summarize(evaluations, settings(2, 1),
                EvaluationMetrics.Inputs.OBSERVED_ONLY);
        assertEquals(2, onlyObserved.labelled());
        assertEquals(1.0, onlyObserved.accuracy());
        assertEquals(0, onlyObserved.withImputedInputs());
        EvaluationMetrics.Summary onlyImputed = EvaluationMetrics.summarize(evaluations, settings(2, 1),
                EvaluationMetrics.Inputs.WITH_IMPUTED);
        assertEquals(3, onlyImputed.labelled());
        assertEquals(2.0 / 3, onlyImputed.accuracy(), 1e-9);
        assertEquals(6, onlyImputed.groups().get(0).predictions(), "group counts always cover everything");
        assertTrue(onlyImputed.notes().stream().anyMatch(n -> n.contains("Restricted to predictions with imputed inputs: 4 of 6")));
    }

    @Test
    void theMinimumSampleIsExplainedAndAFewCorrectAnswersAreNotCalledReliable() {
        EvaluationMetrics.Summary s = EvaluationMetrics.summarize(List.of(labelled(0.9, true), labelled(0.1, false)),
                settings(30, 5));
        assertFalse(s.sufficient());
        assertEquals(30, s.minLabelsForMetrics());
        assertEquals(5, s.minPerClassForAuc());
        assertTrue(s.sampleRequirement().contains("from 30 labelled flights"));
        assertTrue(s.notes().get(0).contains("do not show whether the model is reliable"));
        assertNull(s.accuracy());
        assertTrue(s.notes().stream().anyMatch(n -> n.startsWith("No prediction had fully observed inputs")));
    }

    @Test
    void anUnknownInputsFilterIsRejected() {
        org.junit.jupiter.api.Assertions.assertThrows(com.aerosync.exception.InvalidRequestParameterException.class,
                () -> EvaluationMetrics.Inputs.parse("SOME"));
        assertEquals(EvaluationMetrics.Inputs.ALL, EvaluationMetrics.Inputs.parse(null));
        assertEquals(EvaluationMetrics.Inputs.OBSERVED_ONLY, EvaluationMetrics.Inputs.parse("observed_only"));
    }
}
