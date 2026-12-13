package com.aerosync.controller;

import com.aerosync.dto.evaluation.EvaluationDto;
import com.aerosync.evaluation.EvaluationMetrics;
import com.aerosync.evaluation.EvaluationService;
import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.security.AuthenticatedUser;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * Real-world evaluation of the delay model ({@code /api/evaluation}). Needs a
 * token. Recording predictions and fetching outcomes needs an operations
 * role; predictions are listed only for flights at the caller's airports; the
 * summary holds aggregate counts and rates only.
 */
@RestController
@RequestMapping("/api/evaluation")
public class EvaluationController {

    /**
     * {@code {"flight_iata": "AI101", "flight_date": "2026-11-18", "departure_iata": "BOM"}}: the exact flight
     * instance chosen from a lookup. Date and airport may be left out only while a single upcoming instance matches;
     * otherwise the answer is 409 {@code ambiguous_flight} with the options.
     */
    public record PredictRequest(String flightIata, String flightDate, String departureIata) {
    }

    /** What the deployed model can be evaluated on (its training airports and aircraft types) and the label rule. */
    public record ModelScope(List<String> modelAirports, List<String> modelAircraftTypes, int delayThresholdMinutes,
                             double decisionThreshold) {
    }

    private final EvaluationService evaluation;

    public EvaluationController(EvaluationService evaluation) {
        this.evaluation = evaluation;
    }

    // POST /api/evaluation/predictions: 201 with the new prediction, 200 with the one already recorded.
    @PostMapping("/predictions")
    public ResponseEntity<EvaluationDto> predict(AuthenticatedUser user, @RequestBody PredictRequest request) {
        if (request == null || request.flightIata() == null) {
            throw new InvalidRequestParameterException("flight_iata is required");
        }
        EvaluationService.Created created = evaluation.predict(request.flightIata(), parseDate(request.flightDate()),
                request.departureIata(), user);
        return ResponseEntity.status(created.alreadyExisted() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(EvaluationDto.of(created.evaluation()));
    }

    @GetMapping("/predictions")
    public ResponseEntity<List<EvaluationDto>> predictions(AuthenticatedUser user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(evaluation.list(user).stream().map(EvaluationDto::of).toList());
    }

    // GET /api/evaluation/model-scope: lets the page mark flights the model cannot encode before anyone tries.
    @GetMapping("/model-scope")
    public ResponseEntity<ModelScope> modelScope(AuthenticatedUser user) {
        var settings = evaluation.settings();
        return ResponseEntity.ok(new ModelScope(settings.modelAirports().stream().sorted().toList(),
                settings.modelAircraftTypes().stream().sorted().toList(), settings.delayThresholdMinutes(),
                settings.decisionThreshold()));
    }

    @GetMapping("/summary")
    public ResponseEntity<EvaluationMetrics.Summary> summary(AuthenticatedUser user,
                                                             @RequestParam(value = "model_version", required = false)
                                                             String modelVersion,
                                                             @RequestParam(value = "inputs", required = false)
                                                             String inputs) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(evaluation.summary(modelVersion, EvaluationMetrics.Inputs.parse(inputs), user.scope()));
    }

    // POST /api/evaluation/reconcile: fetch outcomes now (bounded by the per-cycle lookup limit and the budget).
    @PostMapping("/reconcile")
    public ResponseEntity<EvaluationService.ReconcileResult> reconcile(AuthenticatedUser user) {
        if (!user.canOperate()) {
            throw new AccessForbiddenException("Only operations roles can fetch evaluation outcomes");
        }
        return ResponseEntity.ok(evaluation.reconcile(evaluation.settings().maxLookupsPerCycle(), user.scope()));
    }

    private static LocalDate parseDate(String date) {
        if (date == null || date.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(date.trim());
        } catch (DateTimeParseException ex) {
            throw new InvalidRequestParameterException("flight_date must be YYYY-MM-DD");
        }
    }
}
