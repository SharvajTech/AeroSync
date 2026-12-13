package com.aerosync.propagation;

import com.aerosync.model.Aircraft;
import com.aerosync.model.AircraftStatus;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.FlightInstanceStatus;
import com.aerosync.model.FlightSchedule;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Snapshot of an operational-network flight as the propagation and resolution engine see it.
 *
 * @param airline         operating airline of the flight (schedule)
 * @param aircraftAirline operating airline of the assigned aircraft, null without an aircraft
 * @param aircraftStatus  status of the assigned aircraft, null without an aircraft
 */
public record NetworkFlight(UUID flightId, String flightNumber, String origin, String destination,
                            Instant scheduledDeparture, Instant scheduledArrival, int delayMinutes,
                            FlightInstanceStatus status, UUID aircraftId, String aircraftRegistration,
                            String aircraftType, long version, String airline, String aircraftAirline,
                            AircraftStatus aircraftStatus) {

    public static NetworkFlight of(FlightInstance instance) {
        FlightSchedule schedule = instance.getSchedule();
        Aircraft aircraft = instance.getAircraft();
        return new NetworkFlight(instance.getFlightId(), schedule.getFlightNumber(),
                schedule.getOrigin().getIataCode(), schedule.getDestination().getIataCode(),
                schedule.getScheduledDeparture(), schedule.getScheduledArrival(),
                instance.getDelayMinutes() == null ? 0 : instance.getDelayMinutes(),
                instance.getStatus(),
                aircraft == null ? null : aircraft.getAircraftId(),
                aircraft == null ? null : aircraft.getRegistration(),
                aircraft != null ? aircraft.getAircraftType() : schedule.getAircraftType(),
                instance.getVersion() == null ? 0L : instance.getVersion(),
                schedule.getOperatingAirline(),
                aircraft == null ? null : aircraft.getOperatingAirline(),
                aircraft == null ? null : aircraft.getStatus());
    }

    /** Cancelled or diverted: the flight does not carry a delay onwards. */
    public boolean cancelled() {
        return status == FlightInstanceStatus.CANCELLED || status == FlightInstanceStatus.DIVERTED;
    }

    /** Already gone: a delay can no longer change it. */
    public boolean departed() {
        return status == FlightInstanceStatus.DEPARTED || status == FlightInstanceStatus.ARRIVED;
    }

    public boolean open() {
        return !cancelled() && !departed();
    }

    public Instant expectedDeparture(int delay) {
        return scheduledDeparture.plus(Duration.ofMinutes(delay));
    }

    public Instant expectedArrival(int delay) {
        return scheduledArrival.plus(Duration.ofMinutes(delay));
    }
}
