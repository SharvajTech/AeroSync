package com.aerosync.evaluation;

import com.aerosync.model.PredictionEvaluation;
import com.aerosync.model.PredictionEvaluation.OutcomeStatus;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * Real-world metrics of the delay model over labelled evaluations.
 *
 * <p>Honesty rules: rates are only given with at least
 * {@code minLabelsForMetrics} labelled flights; a rate whose denominator is
 * zero is null, not 0; ROC-AUC needs both classes, each with at least
 * {@code minPerClassForAuc} flights; MAE and RMSE are not applicable because
 * the model predicts a probability of delay, not minutes. Flights without a
 * label (pending, cancelled, unavailable) are counted, never scored and never
 * in the confusion matrix.</p>
 *
 * <p>Predictions whose inputs were all observed or provider-sourced are
 * counted apart from those with imputed inputs, and the metrics can be
 * restricted to either group ({@link Inputs}).</p>
 */
public final class EvaluationMetrics {

    /**
     * @param predictions          all evaluations
     * @param labelled             evaluations with an actual outcome (the sample of every metric)
     * @param missingLabels        cancelled + unavailable (no departure delay could be measured)
     * @param sufficient           enough labels for rates
     * @param accuracy             (tp + tn) / labelled
     * @param precision            tp / (tp + fp), null without a predicted delay
     * @param recall               tp / (tp + fn), null without an actual delay
     * @param rocAuc               null unless both classes have enough flights
     * @param brierScore           mean squared error of the probability against the 0/1 outcome
     * @param baseRate             share of labelled flights that were delayed
     * @param withImputedInputs    labelled flights whose prediction used at least one imputed input
     * @param inputs               which predictions the metrics cover ({@link Inputs})
     * @param groups               counts per input group (all, fully observed, with imputed inputs), whatever
     *                             {@code inputs} is
     * @param sampleRequirement    the minimum-sample rule in words
     * @param notes                why a metric is withheld or how to read it
     */
    public record Summary(int predictions, int labelled, int pending, int cancelled, int unavailable,
                          int missingLabels, boolean sufficient, int minLabelsForMetrics, int minPerClassForAuc,
                          ConfusionMatrix confusion, Double accuracy, Double precision, Double recall, Double f1,
                          Double rocAuc, Double brierScore, Double baseRate, Double meanPredictedProbability,
                          int withImputedInputs, int delayThresholdMinutes, double decisionThreshold,
                          String regressionMetrics, List<String> modelVersions, String inputs,
                          List<GroupCount> groups, String sampleRequirement, List<String> notes) {
    }

    /** Which predictions a summary covers. */
    public enum Inputs {
        /** Every prediction. */
        ALL,
        /** Only predictions none of whose inputs was imputed (observed, provider-sourced or reference data). */
        OBSERVED_ONLY,
        /** Only predictions with at least one imputed input. */
        WITH_IMPUTED;

        public boolean includes(PredictionEvaluation e) {
            return switch (this) {
                case ALL -> true;
                case OBSERVED_ONLY -> e.getImputedFeatureCount() == 0;
                case WITH_IMPUTED -> e.getImputedFeatureCount() > 0;
            };
        }

        public static Inputs parse(String value) {
            if (value == null || value.isBlank()) {
                return ALL;
            }
            try {
                return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new com.aerosync.exception.InvalidRequestParameterException(
                        "inputs must be ALL, OBSERVED_ONLY or WITH_IMPUTED");
            }
        }
    }

    /**
     * Sample counts of one input group.
     *
     * @param labelled     flights with an actual outcome
     * @param delayed      labelled flights that were delayed
     * @param onTime       labelled flights that were not
     * @param sufficient   enough labels for rates in this group
     */
    public record GroupCount(String inputs, int predictions, int labelled, int delayed, int onTime, int pending,
                             int missingLabels, boolean sufficient) {
    }

    public record ConfusionMatrix(int truePositive, int falsePositive, int trueNegative, int falseNegative) {
    }

    private EvaluationMetrics() {
    }

    public static Summary summarize(Collection<PredictionEvaluation> evaluations, EvaluationSettings settings) {
        return summarize(evaluations, settings, Inputs.ALL);
    }

    /** Metrics of the predictions in {@code inputs}; the group counts always cover all of {@code evaluations}. */
    public static Summary summarize(Collection<PredictionEvaluation> all, EvaluationSettings settings, Inputs inputs) {
        List<PredictionEvaluation> evaluations = all.stream().filter(inputs::includes).toList();
        List<GroupCount> groups = List.of(group(all, Inputs.ALL, settings), group(all, Inputs.OBSERVED_ONLY, settings),
                group(all, Inputs.WITH_IMPUTED, settings));
        int pending = 0;
        int cancelled = 0;
        int unavailable = 0;
        List<PredictionEvaluation> labelled = new ArrayList<>();
        for (PredictionEvaluation e : evaluations) {
            switch (e.getOutcomeStatus()) {
                case PENDING -> pending++;
                case CANCELLED -> cancelled++;
                case UNAVAILABLE -> unavailable++;
                case LABELLED -> {
                    if (e.getActualDelayed() != null) {
                        labelled.add(e);
                    } else {
                        unavailable++;
                    }
                }
            }
        }
        int tp = 0;
        int fp = 0;
        int tn = 0;
        int fn = 0;
        int imputed = 0;
        double squaredError = 0;
        double probabilitySum = 0;
        for (PredictionEvaluation e : labelled) {
            boolean predicted = e.getDelayProbability() >= settings.decisionThreshold();
            boolean actual = e.getActualDelayed();
            if (predicted && actual) {
                tp++;
            } else if (predicted) {
                fp++;
            } else if (actual) {
                fn++;
            } else {
                tn++;
            }
            if (e.getImputedFeatureCount() > 0) {
                imputed++;
            }
            double outcome = actual ? 1.0 : 0.0;
            squaredError += (e.getDelayProbability() - outcome) * (e.getDelayProbability() - outcome);
            probabilitySum += e.getDelayProbability();
        }
        int n = labelled.size();
        boolean sufficient = n >= settings.minLabelsForMetrics();
        List<String> notes = new ArrayList<>();
        String requirement = "Rates are reported from " + settings.minLabelsForMetrics() + " labelled flights on. "
                + "With fewer, each flight moves accuracy by more than " + (100 / settings.minLabelsForMetrics())
                + " percentage points, so a handful of correct (or wrong) classifications says nothing about how "
                + "reliable the model is. ROC-AUC also needs at least " + settings.minPerClassForAuc()
                + " delayed and " + settings.minPerClassForAuc() + " on-time flights.";
        Double accuracy = null;
        Double precision = null;
        Double recall = null;
        Double f1 = null;
        Double brier = null;
        Double baseRate = null;
        Double meanProbability = null;
        Double auc = null;
        if (!sufficient) {
            notes.add(n + " labelled flight(s); at least " + settings.minLabelsForMetrics()
                    + " are needed before rates are reported. Only counts are shown"
                    + (n > 0 ? ": these few outcomes, right or wrong, do not show whether the model is reliable."
                    : "."));
        } else {
            accuracy = ratio(tp + tn, n);
            precision = ratio(tp, tp + fp);
            recall = ratio(tp, tp + fn);
            f1 = precision == null || recall == null || precision + recall == 0 ? null
                    : 2 * precision * recall / (precision + recall);
            brier = squaredError / n;
            baseRate = ratio(tp + fn, n);
            meanProbability = probabilitySum / n;
            if (precision == null) {
                notes.add("Precision is undefined: the model predicted no delay for any labelled flight");
            }
            if (recall == null) {
                notes.add("Recall is undefined: no labelled flight was delayed");
            }
            int positives = tp + fn;
            int negatives = tn + fp;
            if (positives == 0 || negatives == 0) {
                notes.add("ROC-AUC is undefined: every labelled flight is " + (positives == 0 ? "on time" : "delayed")
                        + "; it needs both delayed and on-time flights");
            } else if (positives >= settings.minPerClassForAuc() && negatives >= settings.minPerClassForAuc()) {
                auc = rocAuc(labelled);
            } else {
                notes.add("ROC-AUC needs at least " + settings.minPerClassForAuc() + " delayed and "
                        + settings.minPerClassForAuc() + " on-time flights (have " + positives + " and " + negatives + ")");
            }
            notes.add("Compare accuracy with the base rate: always answering the majority class would score "
                    + String.format(java.util.Locale.ROOT, "%.2f", Math.max(baseRate, 1 - baseRate)));
        }
        if (imputed > 0) {
            notes.add(imputed + " of " + n + " labelled predictions used imputed inputs (training medians for data "
                    + "AeroSync has no real source for): these metrics describe the model under missing "
                    + "operational data, not with complete inputs");
        }
        if (cancelled + unavailable > 0) {
            notes.add((cancelled + unavailable) + " prediction(s) have no label (cancelled or no actual departure "
                    + "reported) and are excluded");
        }
        if (!all.isEmpty() && groups.get(1).predictions() == 0) {
            notes.add("No prediction had fully observed inputs: AeroSync has no real source for crew duty hours, "
                    + "route delay history, aircraft age or gate turnaround, so these are always imputed");
        }
        if (inputs != Inputs.ALL) {
            notes.add("Restricted to " + (inputs == Inputs.OBSERVED_ONLY ? "predictions with fully observed inputs"
                    : "predictions with imputed inputs") + ": " + evaluations.size() + " of " + all.size());
        }
        List<String> versions = evaluations.stream().map(PredictionEvaluation::getModelVersion).distinct().sorted()
                .toList();
        if (versions.size() > 1) {
            notes.add("Predictions of " + versions.size() + " model versions are mixed; filter by version to compare");
        }
        return new Summary(evaluations.size(), n, pending, cancelled, unavailable, cancelled + unavailable, sufficient,
                settings.minLabelsForMetrics(), settings.minPerClassForAuc(), new ConfusionMatrix(tp, fp, tn, fn),
                accuracy, precision, recall, f1, auc, brier, baseRate, meanProbability, imputed,
                settings.delayThresholdMinutes(), settings.decisionThreshold(),
                "Not applicable: the model predicts a probability of delay, not minutes "
                + "(MAE/RMSE would need a minutes prediction)", versions, inputs.name(), groups, requirement,
                List.copyOf(notes));
    }

    private static GroupCount group(Collection<PredictionEvaluation> all, Inputs inputs, EvaluationSettings settings) {
        int predictions = 0;
        int delayed = 0;
        int onTime = 0;
        int pending = 0;
        int missing = 0;
        for (PredictionEvaluation e : all) {
            if (!inputs.includes(e)) {
                continue;
            }
            predictions++;
            if (labelled(e)) {
                if (e.getActualDelayed()) {
                    delayed++;
                } else {
                    onTime++;
                }
            } else if (e.getOutcomeStatus() == OutcomeStatus.PENDING) {
                pending++;
            } else {
                missing++;
            }
        }
        return new GroupCount(inputs.name(), predictions, delayed + onTime, delayed, onTime, pending, missing,
                delayed + onTime >= settings.minLabelsForMetrics());
    }

    private static Double ratio(int numerator, int denominator) {
        return denominator == 0 ? null : (double) numerator / denominator;
    }

    /** Mann-Whitney U form of ROC-AUC; ties count one half. */
    static double rocAuc(List<PredictionEvaluation> labelled) {
        List<PredictionEvaluation> sorted = new ArrayList<>(labelled);
        sorted.sort(Comparator.comparingDouble(PredictionEvaluation::getDelayProbability));
        double rankSumPositives = 0;
        int positives = 0;
        int i = 0;
        while (i < sorted.size()) {
            int j = i;
            while (j + 1 < sorted.size()
                    && sorted.get(j + 1).getDelayProbability() == sorted.get(i).getDelayProbability()) {
                j++;
            }
            double averageRank = (i + j) / 2.0 + 1;   // ranks are 1-based
            for (int k = i; k <= j; k++) {
                if (Boolean.TRUE.equals(sorted.get(k).getActualDelayed())) {
                    rankSumPositives += averageRank;
                    positives++;
                }
            }
            i = j + 1;
        }
        int negatives = sorted.size() - positives;
        if (positives == 0 || negatives == 0) {
            throw new IllegalArgumentException("ROC-AUC needs delayed and on-time flights");
        }
        return (rankSumPositives - positives * (positives + 1) / 2.0) / ((double) positives * negatives);
    }

    /** Only the outcome statuses that carry a label. */
    static boolean labelled(PredictionEvaluation evaluation) {
        return evaluation.getOutcomeStatus() == OutcomeStatus.LABELLED && evaluation.getActualDelayed() != null;
    }
}
