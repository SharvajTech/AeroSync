package com.aerosync.repository;

import com.aerosync.model.AircraftStatus;
import com.aerosync.model.FlightInstance;
import com.aerosync.model.FlightInstanceStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * All graph queries fetch the schedule, both airports and the aircraft in the
 * same SQL statement, so building a graph never triggers lazy loading (N+1).
 */
@Repository
public interface FlightInstanceRepository extends JpaRepository<FlightInstance, UUID> {

    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin
            join fetch s.destination
            left join fetch fi.aircraft
            left join fetch fi.assignedGate
            where s.serviceDate = :serviceDate
            """)
    List<FlightInstance> findGraphFlightsByServiceDate(@Param("serviceDate") LocalDate serviceDate);

    /** Flights of the service date departing from or arriving at one of the airports (airport-scoped network). */
    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin o
            join fetch s.destination dest
            left join fetch fi.aircraft
            left join fetch fi.assignedGate
            where s.serviceDate = :serviceDate
              and (o.iataCode in :iataCodes or dest.iataCode in :iataCodes)
            """)
    List<FlightInstance> findGraphFlightsByServiceDateTouchingAirports(@Param("serviceDate") LocalDate serviceDate,
                                                                      @Param("iataCodes") Collection<String> iataCodes);

    /** Departures from, and arrivals at, one airport within [windowStart, windowEnd). */
    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin o
            join fetch s.destination dest
            left join fetch fi.aircraft
            left join fetch fi.assignedGate
            where (o.iataCode = :iataCode
                   and s.scheduledDeparture >= :windowStart and s.scheduledDeparture < :windowEnd)
               or (dest.iataCode = :iataCode
                   and s.scheduledArrival >= :windowStart and s.scheduledArrival < :windowEnd)
            """)
    List<FlightInstance> findAirportMovements(@Param("iataCode") String iataCode,
                                              @Param("windowStart") Instant windowStart,
                                              @Param("windowEnd") Instant windowEnd);

    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin
            join fetch s.destination
            left join fetch fi.aircraft
            left join fetch fi.assignedGate
            where fi.flightId in :flightIds
            """)
    List<FlightInstance> findGraphFlightsByIds(@Param("flightIds") Collection<UUID> flightIds);

    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin
            join fetch s.destination
            left join fetch fi.aircraft
            left join fetch fi.assignedGate
            where fi.flightId = :flightId
            """)
    Optional<FlightInstance> findGraphFlightById(@Param("flightId") UUID flightId);

    boolean existsBySchedule_ScheduleId(UUID scheduleId);

    // ── Stage 4: ingestion and disruption monitoring ─────────────────────────

    Optional<FlightInstance> findBySchedule_ScheduleId(UUID scheduleId);

    /**
     * Flights that are running late: scheduled to depart in the window, not
     * finished, and either carrying a recorded delay or marked delayed.
     */
    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin
            join fetch s.destination
            left join fetch fi.aircraft
            left join fetch fi.assignedGate
            where s.scheduledDeparture >= :windowStart and s.scheduledDeparture < :windowEnd
              and fi.status not in :finished
              and (fi.delayMinutes >= :minDelayMinutes or fi.status = :delayedStatus)
            """)
    List<FlightInstance> findLateFlights(@Param("windowStart") Instant windowStart,
                                         @Param("windowEnd") Instant windowEnd,
                                         @Param("minDelayMinutes") int minDelayMinutes,
                                         @Param("delayedStatus") FlightInstanceStatus delayedStatus,
                                         @Param("finished") Collection<FlightInstanceStatus> finished);

    /** Flights still to depart in the window whose assigned aircraft is not available. */
    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin
            join fetch s.destination
            join fetch fi.aircraft a
            left join fetch fi.assignedGate
            where s.scheduledDeparture >= :windowStart and s.scheduledDeparture < :windowEnd
              and fi.status in :pending
              and a.status in :unavailable
            """)
    List<FlightInstance> findFlightsWithUnavailableAircraft(@Param("windowStart") Instant windowStart,
                                                            @Param("windowEnd") Instant windowEnd,
                                                            @Param("pending") Collection<FlightInstanceStatus> pending,
                                                            @Param("unavailable") Collection<AircraftStatus> unavailable);

    // ── Stage 5: aircraft swaps ─────────────────────────────────────────────

    /** Departures from an airport in a window, with their aircraft. */
    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin o
            join fetch s.destination
            left join fetch fi.aircraft a
            left join fetch a.currentAirport
            where o.iataCode = :iataCode
              and s.scheduledDeparture >= :windowStart and s.scheduledDeparture < :windowEnd
            """)
    List<FlightInstance> findDeparturesInWindow(@Param("iataCode") String iataCode,
                                                @Param("windowStart") Instant windowStart,
                                                @Param("windowEnd") Instant windowEnd);

    /** Legs of the given aircraft departing in a window. */
    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin
            join fetch s.destination
            join fetch fi.aircraft a
            where a.aircraftId in :aircraftIds
              and s.scheduledDeparture >= :windowStart and s.scheduledDeparture < :windowEnd
            """)
    List<FlightInstance> findByAircraftInWindow(@Param("aircraftIds") Collection<UUID> aircraftIds,
                                                @Param("windowStart") Instant windowStart,
                                                @Param("windowEnd") Instant windowEnd);

    /** Every leg of the given aircraft departing at or after {@code from} (its whole remaining rotation). */
    @Query("""
            select fi from FlightInstance fi
            join fetch fi.schedule s
            join fetch s.origin
            join fetch s.destination
            join fetch fi.aircraft a
            left join fetch a.currentAirport
            where a.aircraftId in :aircraftIds
              and s.scheduledDeparture >= :from
            """)
    List<FlightInstance> findByAircraftFrom(@Param("aircraftIds") Collection<UUID> aircraftIds,
                                            @Param("from") Instant from);
}
