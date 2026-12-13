package com.aerosync.ingestion.aviationstack;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * One flight of an Aviationstack {@code /flights} answer, with every time
 * converted to a UTC instant. Fields the provider did not send are null;
 * nothing is filled in.
 *
 * @param flightDate   {@code flight_date}: the service date in the departure airport's local time
 * @param flightStatus {@code flight_status} as sent (scheduled, active, landed, cancelled, incident, diverted)
 * @param warnings     what could not be read as documented (for example a time without a time zone)
 */
public record AviationstackFlight(LocalDate flightDate, String flightStatus, String airlineIata, String airlineName,
                                  String flightIata, String flightIcao, String flightNumber, Leg departure,
                                  Leg arrival, String aircraftRegistration, String aircraftIcao24,
                                  String aircraftIata, List<String> warnings) {

    /**
     * One end of the flight.
     *
     * @param timezone     IANA time zone of the airport ({@code timezone}), used to read the local times
     * @param delayMinutes {@code delay}: the provider's delay in minutes, null when not reported
     */
    public record Leg(String iata, String icao, String timezone, Instant scheduled, Instant estimated,
                      Instant actual, Integer delayMinutes) {
    }

    /** The provider marks the flight as finished: its times will not change any more. */
    public boolean finished() {
        return flightStatus != null && switch (flightStatus) {
            case "landed", "cancelled", "diverted" -> true;
            default -> false;
        };
    }
}
