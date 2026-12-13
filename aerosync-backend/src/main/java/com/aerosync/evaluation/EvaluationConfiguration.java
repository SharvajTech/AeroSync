package com.aerosync.evaluation;

import com.aerosync.flightstatus.FlightStatusService;
import com.aerosync.model.WeatherReport;
import com.aerosync.repository.PredictionEvaluationRepository;
import com.aerosync.service.WeatherService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Wires the real-world evaluation ({@code aerosync.evaluation.*}). */
@Configuration
public class EvaluationConfiguration {

    @Bean
    public EvaluationSettings evaluationSettings(
            @Value("${aerosync.evaluation.enabled:true}") boolean enabled,
            @Value("${aerosync.evaluation.delay-threshold-minutes:15}") int delayThresholdMinutes,
            @Value("${aerosync.evaluation.decision-threshold:0.5}") double decisionThreshold,
            @Value("${aerosync.evaluation.min-labels-for-metrics:30}") int minLabels,
            @Value("${aerosync.evaluation.min-per-class-for-auc:5}") int minPerClass,
            @Value("${aerosync.evaluation.outcome-delay-minutes:120}") long outcomeDelayMinutes,
            @Value("${aerosync.evaluation.outcome-give-up-hours:36}") long giveUpHours,
            @Value("${aerosync.evaluation.max-lookups-per-cycle:5}") int maxLookups,
            @Value("${aerosync.evaluation.model-airports:BOM,DEL,BLR,HYD,CCU,MAA,AMD,GOI,PNQ}") String airports,
            @Value("${aerosync.evaluation.model-aircraft-types:A320,B737,A321,ATR72,B777}") String aircraftTypes) {
        return new EvaluationSettings(enabled, delayThresholdMinutes, decisionThreshold, minLabels, minPerClass,
                Duration.ofMinutes(outcomeDelayMinutes), Duration.ofHours(giveUpHours), maxLookups, codes(airports),
                codes(aircraftTypes));
    }

    @Bean
    public EvaluationModelClient evaluationModelClient(@Value("${ml.service.url:http://localhost:8000}") String url,
                                                       @Value("${ml.service.timeout-seconds:10}") long timeoutSeconds) {
        return new EvaluationModelClient(url, Duration.ofSeconds(timeoutSeconds));
    }

    @Bean
    public EvaluationService evaluationService(FlightStatusService flightStatus, EvaluationModelClient model,
                                               PredictionEvaluationRepository evaluations, EvaluationSettings settings,
                                               WeatherService weatherService, Clock clock) {
        // Only a measured, current observation counts as observed weather; otherwise the input is imputed.
        EvaluationFeatureBuilder.WeatherLookup weather = airport -> weatherService.currentObservation(airport)
                .filter(report -> report.getKind() == WeatherReport.Kind.OBSERVATION)
                .map(report -> new EvaluationFeatureBuilder.WeatherObservation(report.getSeverityScore(),
                        report.getValidAt()));
        return new EvaluationService(flightStatus, model, evaluations, settings, weather, clock);
    }

    private static Set<String> codes(String csv) {
        return Arrays.stream(csv.split(","))
                .map(code -> code.trim().toUpperCase(Locale.ROOT))
                .filter(code -> !code.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }
}
