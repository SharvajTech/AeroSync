package com.aerosync.controller;

import com.aerosync.dto.flightstatus.FlightStatusDto;
import com.aerosync.exception.AccessForbiddenException;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.flightstatus.FlightStatusService;
import com.aerosync.model.ExternalFlightStatus;
import com.aerosync.security.AuthenticatedUser;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * Flight status from Aviationstack ({@code GET /api/flight-status}).
 *
 * <p>Needs a token. Only operations roles make AeroSync call the provider
 * (each call uses the monthly request budget); viewers read what is stored.
 * Records are shown only for flights departing from or arriving at one of
 * the caller's airports (403 otherwise). The API key never leaves the
 * backend.</p>
 */
@RestController
public class FlightStatusController {

    private final FlightStatusService flightStatus;

    public FlightStatusController(FlightStatusService flightStatus) {
        this.flightStatus = flightStatus;
    }

    @GetMapping("/api/flight-status")
    public ResponseEntity<FlightStatusDto> lookup(AuthenticatedUser user, @RequestParam("flight") String flight,
                                                  @RequestParam(value = "date", required = false) String date) {
        LocalDate serviceDate = parseDate(date);
        boolean callable = user.canOperate();
        FlightStatusService.Lookup lookup = flightStatus.lookup(flight, serviceDate, callable);
        List<ExternalFlightStatus> visible = lookup.records().stream()
                .filter(r -> user.scope().canView(r.getDepartureIata(), r.getArrivalIata()))
                .toList();
        if (!lookup.records().isEmpty() && visible.isEmpty()) {
            throw new AccessForbiddenException("Flight " + lookup.flightIata()
                    + " does not depart from or arrive at one of your authorized airports");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(FlightStatusDto.of(lookup, visible, callable));
    }

    private static LocalDate parseDate(String date) {
        if (date == null || date.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(date.trim());
        } catch (DateTimeParseException ex) {
            throw new InvalidRequestParameterException("date must be YYYY-MM-DD");
        }
    }
}
