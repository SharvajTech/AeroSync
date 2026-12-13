package com.aerosync.controller;

import com.aerosync.dto.propagation.DecisionDto;
import com.aerosync.dto.propagation.DisruptionSummaryDto;
import com.aerosync.dto.propagation.PageDto;
import com.aerosync.dto.propagation.PropagationTreeDto;
import com.aerosync.dto.propagation.ProposalDto;
import com.aerosync.dto.propagation.ReportDisruptionRequest;
import com.aerosync.events.OperationalEventDto;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.ResourceNotFoundException;
import com.aerosync.model.Disruption;
import com.aerosync.model.Disruption.DisruptionSeverity;
import com.aerosync.model.Disruption.DisruptionType;
import com.aerosync.propagation.DisruptionQueryService;
import com.aerosync.propagation.DisruptionWorkflowService;
import com.aerosync.propagation.DisruptionWorkflowService.ReportCommand;
import com.aerosync.propagation.DisruptionWorkflowService.ReportOutcome;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import com.aerosync.service.DisruptionService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Disruption endpoints. Stage 3: a user sees the disruptions of flights at
 * their airports; triggering needs an operator role and the flight's
 * departure airport. Stage 5: shared disruptions of operational-network
 * flights ({@code POST /api/disruptions}), their propagation, airport-specific
 * proposals, history and activity; a propagated disruption is visible at every
 * airport it reached.
 */
@RestController
@RequestMapping("/api/disruptions")
@RequiredArgsConstructor
@CrossOrigin(origins = {"http://localhost:3000"})
public class DisruptionController {

    private final DisruptionService disruptionService;
    private final DisruptionWorkflowService workflow;
    private final DisruptionQueryService queries;

    // GET /api/disruptions?airport=BOM             -> disruption records (unchanged)
    // GET /api/disruptions?airport=BOM&view=summary -> Stage 5 summaries (workflow, airports, hops, counts)
    @GetMapping
    public ResponseEntity<?> getAll(
            AuthenticatedUser user,
            @RequestParam(name = "airport", required = false) String airport,
            @RequestParam(name = "view", required = false) String view) {
        AirportScope scope = user.scope().narrowTo(AirportScope.parseCsv(airport));
        if (view == null || view.isBlank()) {
            return ResponseEntity.ok(disruptionService.getDisruptions(scope));
        }
        if (!"summary".equalsIgnoreCase(view.trim())) {
            throw new InvalidRequestParameterException("view must be 'summary' or omitted");
        }
        List<DisruptionSummaryDto> summaries = queries.summaries(user, scope);
        return ResponseEntity.ok(summaries);
    }

    // POST /api/disruptions  { "flight_id": "<uuid>", "type": "AIRCRAFT_FAULT", "delay_minutes": 120,
    //                          "severity": "HIGH", "description": "...", "idempotency_key": "<uuid>" }
    // 201 with the new shared disruption (already propagated, proposals generated),
    // 200 with the existing one when the same report arrives again.
    @PostMapping
    public ResponseEntity<DisruptionSummaryDto> report(AuthenticatedUser user,
                                                       @RequestBody ReportDisruptionRequest request) {
        if (request == null) {
            throw new InvalidRequestParameterException("A request body is required");
        }
        ReportOutcome outcome = workflow.report(new ReportCommand(request.flightId(),
                parseEnum(DisruptionType.class, request.type(), "type"), request.delayMinutes(),
                request.severity() == null ? null : parseEnum(DisruptionSeverity.class, request.severity(), "severity"),
                request.description(), request.idempotencyKey()), user);
        DisruptionSummaryDto body = queries.detail(outcome.disruption().getId(), user);
        return ResponseEntity.status(outcome.created() ? HttpStatus.CREATED : HttpStatus.OK).body(body);
    }

    @GetMapping("/{id}")
    public ResponseEntity<DisruptionSummaryDto> detail(AuthenticatedUser user, @PathVariable("id") long id) {
        return ResponseEntity.ok(queries.detail(id, user));
    }

    @GetMapping("/{id}/propagation")
    public ResponseEntity<PropagationTreeDto> propagation(AuthenticatedUser user, @PathVariable("id") long id) {
        return ResponseEntity.ok(queries.propagation(id, user));
    }

    @GetMapping("/{id}/proposals")
    public ResponseEntity<List<ProposalDto>> proposals(AuthenticatedUser user, @PathVariable("id") long id,
                                                       @RequestParam(name = "airport", required = false) String airport) {
        return ResponseEntity.ok(queries.proposals(id, user, airport));
    }

    // POST /api/disruptions/{id}/proposals/generate?airport=BLR
    // Re-evaluates and (re)generates the airport's proposals. Idempotent; controllers of that airport only.
    @PostMapping("/{id}/proposals/generate")
    public ResponseEntity<List<ProposalDto>> generate(AuthenticatedUser user, @PathVariable("id") long id,
                                                      @RequestParam(name = "airport") String airport) {
        user.requireOperatorRole();
        String code = airport.trim().toUpperCase(Locale.ROOT);
        DisruptionSummaryDto disruption = queries.detail(id, user);
        user.scope().requireOperate(code, "Airport " + code);
        if (disruption.airports() == null || disruption.airports().stream().noneMatch(a -> a.airport().equals(code))) {
            throw new ResourceNotFoundException("Airport " + code + " is not involved in disruption " + id);
        }
        workflow.refreshAirportIsolated(id, code, user.username());
        return ResponseEntity.ok(queries.proposals(id, user, code));
    }

    @GetMapping("/{id}/history")
    public ResponseEntity<PageDto<DecisionDto>> history(AuthenticatedUser user, @PathVariable("id") long id,
                                                        @RequestParam(name = "page", defaultValue = "0") int page,
                                                        @RequestParam(name = "size", defaultValue = "25") int size) {
        return ResponseEntity.ok(queries.history(id, user, page, size));
    }

    @GetMapping("/{id}/activity")
    public ResponseEntity<PageDto<OperationalEventDto>> activity(AuthenticatedUser user, @PathVariable("id") long id,
                                                                 @RequestParam(name = "page", defaultValue = "0") int page,
                                                                 @RequestParam(name = "size", defaultValue = "25") int size) {
        return ResponseEntity.ok(queries.activity(user, user.scope(), id, page, size));
    }

    // POST /api/disruptions/{id}/resolve  { "reason": "..." }  (controllers of the origin airport)
    @PostMapping("/{id}/resolve")
    public ResponseEntity<DisruptionSummaryDto> resolve(AuthenticatedUser user, @PathVariable("id") long id,
                                                        @RequestBody(required = false) Map<String, String> body) {
        queries.detail(id, user);
        workflow.resolve(id, body == null ? null : body.get("reason"), user);
        return ResponseEntity.ok(queries.detail(id, user));
    }

    static <E extends Enum<E>> E parseEnum(Class<E> type, String value, String field) {
        if (value == null || value.isBlank()) {
            throw new InvalidRequestParameterException(field + " is required");
        }
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestParameterException("Unknown " + field + ": " + value);
        }
    }

    // GET /api/disruptions/active?airport=BOM
    @GetMapping("/active")
    public ResponseEntity<List<Disruption>> getActive(
            AuthenticatedUser user,
            @RequestParam(name = "airport", required = false) String airport) {
        AirportScope scope = user.scope().narrowTo(AirportScope.parseCsv(airport));
        return ResponseEntity.ok(disruptionService.getActiveDisruptions(scope));
    }

    // POST /api/disruptions/trigger
    // Body: { "flightId": "AI-202", "type": "WEATHER_DELAY",
    //         "delayMinutes": 90 }
    @PostMapping("/trigger")
    public ResponseEntity<Disruption> trigger(
            AuthenticatedUser user,
            @RequestParam String flightId,
            @RequestParam DisruptionType type,
            @RequestParam int delayMinutes) {
        user.requireOperatorRole();
        return ResponseEntity.ok(
                disruptionService.triggerDisruption(
                        flightId, type, delayMinutes, user.scope()));
    }

    // POST /api/disruptions/simulate
    // Triggers a random disruption on a random HIGH risk flight
    @PostMapping("/simulate")
    public ResponseEntity<Disruption> simulate(AuthenticatedUser user) {
        user.requireOperatorRole();
        return ResponseEntity.ok(disruptionService.simulateRandom(user.scope()));
    }
}