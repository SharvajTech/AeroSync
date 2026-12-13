package com.aerosync.propagation;

import com.aerosync.model.Aircraft;
import com.aerosync.model.AircraftStatus;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.FlightInstanceStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Feasibility checks of an aircraft swap that are shared by proposal
 * generation ({@link JpaSwapCandidateFinder}) and execution
 * ({@link ProposalExecutor}), so an approval is re-checked with exactly the
 * rules that produced it.
 *
 * <p>An aircraft is never assumed to be available because a schedule shows
 * it on the ground: the leg that brings it to the airport must exist, must
 * not be cancelled or diverted, and its arrival is taken from the recorded
 * actual time, else the estimate, else the schedule plus the recorded delay.
 * The evidence used is reported with the result.</p>
 */
public final class SwapFeasibility {

    /** How far back an aircraft's previous leg is looked for. */
    public static final Duration LOOKBACK = Duration.ofHours(24);

    /** How the partner aircraft's presence at the airport is known. */
    public enum Evidence {
        /** Its previous leg arrived at the airport (recorded). */
        ARRIVED,
        /** Its previous leg is scheduled or under way to the airport: available only if it arrives as expected. */
        EXPECTED,
        /** No leg in the lookback; the aircraft record places it at the airport (not a live position). */
        AIRCRAFT_RECORD
    }

    public record Availability(Instant availableAt, Evidence evidence, String detail) {
    }

    /** Either an availability or the reason the aircraft is not available. */
    public record Result(Availability availability, String rejection) {

        static Result rejected(String reason) {
            return new Result(null, reason);
        }

        public boolean available() {
            return availability != null;
        }
    }

    private SwapFeasibility() {
    }

    /** Statuses of a flight that a swap may still reassign. */
    public static boolean reassignable(FlightInstanceStatus status) {
        return status == null || status == FlightInstanceStatus.SCHEDULED || status == FlightInstanceStatus.DELAYED;
    }

    /**
     * Why {@code partnerAircraft} may not operate the delayed flight, or null.
     *
     * @param flightAirline         operating airline of the delayed flight
     * @param flightAircraftType    aircraft type the delayed flight is planned with
     * @param flightAircraftAirline operator of the delayed flight's aircraft (which takes over the partner flight)
     * @param partnerAirline        operating airline of the partner flight
     */
    public static String aircraftRejection(Aircraft partnerAircraft, String flightAirline, String flightAircraftType,
                                           String flightAircraftAirline, String partnerAirline, SwapRules rules) {
        if (partnerAircraft == null) {
            return "no aircraft is assigned";
        }
        if (partnerAircraft.getStatus() != AircraftStatus.ACTIVE) {
            return partnerAircraft.getRegistration() + " is " + partnerAircraft.getStatus();
        }
        if (!rules.compatible(flightAircraftType, partnerAircraft.getAircraftType())) {
            return partnerAircraft.getRegistration() + " is a " + partnerAircraft.getAircraftType()
                    + ", not interchangeable with " + flightAircraftType;
        }
        if (flightAirline != null && !flightAirline.equals(partnerAircraft.getOperatingAirline())) {
            return partnerAircraft.getRegistration() + " is operated by " + partnerAircraft.getOperatingAirline()
                    + ", the flight by " + flightAirline;
        }
        if (flightAircraftAirline != null && partnerAirline != null && !flightAircraftAirline.equals(partnerAirline)) {
            return "the delayed aircraft is operated by " + flightAircraftAirline + ", the partner flight by "
                    + partnerAirline;
        }
        return null;
    }

    /**
     * When the partner flight's aircraft can be at {@code airport} ready for
     * another departure.
     *
     * @param partnerFlight     the flight whose aircraft would be taken
     * @param aircraftLegs      legs of that aircraft from at least {@link #LOOKBACK} before {@code notBefore}
     * @param airport           the swap airport
     * @param turnaroundMinutes minimum turnaround after its previous leg arrives
     * @param notBefore         the earliest time it is needed (the delayed flight's scheduled departure)
     */
    public static Result partnerAvailability(FlightInstance partnerFlight, List<FlightInstance> aircraftLegs,
                                             String airport, int turnaroundMinutes, Instant notBefore) {
        Aircraft aircraft = partnerFlight.getAircraft();
        Instant partnerDeparture = partnerFlight.getSchedule().getScheduledDeparture();
        Comparator<FlightInstance> byDeparture = Comparator
                .comparing((FlightInstance leg) -> leg.getSchedule().getScheduledDeparture())
                .thenComparing(FlightInstance::getFlightId);
        List<FlightInstance> before = aircraftLegs.stream()
                .filter(leg -> !leg.getFlightId().equals(partnerFlight.getFlightId()))
                .filter(leg -> leg.getSchedule().getScheduledDeparture().isBefore(partnerDeparture))
                .sorted(byDeparture)
                .toList();
        // A cancelled leg that was to bring the aircraft here means it is not coming.
        if (!before.isEmpty()) {
            FlightInstance last = before.get(before.size() - 1);
            if (last.getStatus() == FlightInstanceStatus.CANCELLED
                    && airport.equals(last.getSchedule().getDestination().getIataCode())) {
                return Result.rejected("its inbound flight " + last.getSchedule().getFlightNumber() + " to " + airport
                        + " is cancelled");
            }
        }
        // The leg flown just before the partner flight; another cancelled leg does not move the aircraft.
        FlightInstance previous = before.stream()
                .filter(leg -> leg.getStatus() != FlightInstanceStatus.CANCELLED)
                .reduce((first, second) -> second)
                .orElse(null);
        if (previous == null) {
            String current = aircraft.getCurrentAirport() == null ? null : aircraft.getCurrentAirport().getIataCode();
            if (!airport.equals(current)) {
                return Result.rejected("no leg brings " + aircraft.getRegistration() + " to " + airport
                        + " and its record places it " + (current == null ? "nowhere" : "at " + current));
            }
            return new Result(new Availability(notBefore, Evidence.AIRCRAFT_RECORD, "No leg in the previous "
                    + LOOKBACK.toHours() + " h; the aircraft record places " + aircraft.getRegistration() + " at "
                    + airport + " (not a live position)"), null);
        }
        String number = previous.getSchedule().getFlightNumber();
        if (previous.getStatus() == FlightInstanceStatus.DIVERTED) {
            return Result.rejected("its previous leg " + number + " was diverted");
        }
        String destination = previous.getSchedule().getDestination().getIataCode();
        if (!airport.equals(destination)) {
            return Result.rejected("after " + number + " it is at " + destination + ", not " + airport);
        }
        Instant arrival;
        Evidence evidence;
        String detail;
        if (previous.getStatus() == FlightInstanceStatus.ARRIVED && previous.getActualArrival() != null) {
            arrival = previous.getActualArrival();
            evidence = Evidence.ARRIVED;
            detail = aircraft.getRegistration() + " arrived at " + airport + " on " + number + " (recorded arrival)";
        } else {
            arrival = previous.getEstimatedArrival() != null ? previous.getEstimatedArrival()
                    : previous.getSchedule().getScheduledArrival().plus(Duration.ofMinutes(
                    previous.getDelayMinutes() == null ? 0 : previous.getDelayMinutes()));
            if (previous.getStatus() == FlightInstanceStatus.ARRIVED) {
                evidence = Evidence.ARRIVED;
                detail = aircraft.getRegistration() + " arrived at " + airport + " on " + number
                        + " (no actual arrival time recorded; estimated)";
            } else {
                evidence = Evidence.EXPECTED;
                detail = aircraft.getRegistration() + " is expected at " + airport + " on " + number + " ("
                        + Objects.toString(previous.getStatus(), "SCHEDULED") + "), not yet arrived";
            }
        }
        Instant ready = arrival.plus(Duration.ofMinutes(turnaroundMinutes));
        return new Result(new Availability(ready.isBefore(notBefore) ? notBefore : ready, evidence, detail), null);
    }
}
