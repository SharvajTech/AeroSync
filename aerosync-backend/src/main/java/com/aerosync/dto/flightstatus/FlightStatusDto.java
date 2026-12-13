package com.aerosync.dto.flightstatus;

import com.aerosync.flightstatus.FlightStatusService;
import com.aerosync.model.ExternalFlightStatus;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * A flight-status lookup ({@code GET /api/flight-status}). Every time is a UTC
 * instant; fields the provider did not report are omitted, never guessed.
 *
 * @param source           PROVIDER (asked now) or CACHE (stored answer)
 * @param providerCallable whether this user may make AeroSync ask the provider (operations roles)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FlightStatusDto(String flightIata, LocalDate requestedDate, String dataSource, String source,
                              Instant retrievedAt, boolean providerCallable, List<RecordDto> records,
                              List<String> notes) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RecordDto(LocalDate flightDate, String departureIata, String arrivalIata, String airlineIata,
                            String flightStatus, Instant scheduledDeparture, Instant estimatedDeparture,
                            Instant actualDeparture, Integer departureDelayMinutes, Instant scheduledArrival,
                            Instant estimatedArrival, Instant actualArrival, Integer arrivalDelayMinutes,
                            String departureTimezone, String arrivalTimezone, String aircraftRegistration,
                            String aircraftType, String warnings, Instant firstRetrievedAt, Instant retrievedAt) {

        public static RecordDto of(ExternalFlightStatus row) {
            return new RecordDto(row.getFlightDate(), row.getDepartureIata(), row.getArrivalIata(),
                    row.getAirlineIata(), row.getFlightStatus(), row.getScheduledDeparture(),
                    row.getEstimatedDeparture(), row.getActualDeparture(), row.getDepartureDelayMinutes(),
                    row.getScheduledArrival(), row.getEstimatedArrival(), row.getActualArrival(),
                    row.getArrivalDelayMinutes(), row.getDepartureTimezone(), row.getArrivalTimezone(),
                    row.getAircraftRegistration(), row.getAircraftType(), row.getWarnings(),
                    row.getFirstRetrievedAt(), row.getRetrievedAt());
        }
    }

    public static FlightStatusDto of(FlightStatusService.Lookup lookup, List<ExternalFlightStatus> visible,
                                     boolean providerCallable) {
        return new FlightStatusDto(lookup.flightIata(), lookup.requestedDate(), "AVIATIONSTACK",
                lookup.source().name(), lookup.retrievedAt(), providerCallable,
                visible.stream().map(RecordDto::of).toList(), lookup.notes());
    }
}
