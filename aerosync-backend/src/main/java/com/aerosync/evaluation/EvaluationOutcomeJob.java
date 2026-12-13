package com.aerosync.evaluation;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Fetches the outcomes of evaluated flights in the background (every 30
 * minutes by default). Does nothing when evaluation is off or Aviationstack
 * is not available, and never makes more than
 * {@code aerosync.evaluation.max-lookups-per-cycle} requests per run.
 */
@Slf4j
@Component
public class EvaluationOutcomeJob {

    private final EvaluationService evaluation;

    public EvaluationOutcomeJob(EvaluationService evaluation) {
        this.evaluation = evaluation;
    }

    @Scheduled(fixedDelayString = "${aerosync.evaluation.outcome-check-ms:1800000}",
            initialDelayString = "${aerosync.evaluation.outcome-initial-delay-ms:120000}")
    public void tick() {
        try {
            evaluation.reconcile(evaluation.settings().maxLookupsPerCycle());
        } catch (RuntimeException ex) {
            log.error("event=evaluation_reconcile_failed error={}", ex.getClass().getSimpleName());
        }
    }
}
