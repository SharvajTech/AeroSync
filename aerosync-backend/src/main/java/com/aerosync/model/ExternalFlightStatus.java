package com.aerosync.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * What an external flight-status provider reported for one flight on one
 * service date (table {@code external_flight_status}). Fields the provider
 * did not send stay null; nothing is derived or filled in. Kept apart from
 * the operational network: a lookup never changes a flight instance.
 */
@Entity
@Table(name = "external_flight_status", uniqueConstraints = @UniqueConstraint(name = "uk_external_flight_status",
        columnNames = {"data_source", "flight_iata", "flight_date", "departure_iata"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExternalFlightStatus {

    @Id
    @Column(name = "status_id", nullable = false, updatable = false)
    private UUID statusId;

    @Column(name = "data_source", nullable = false, length = 40)
    private String dataSource;

    @Column(name = "flight_iata", nullable = false, length = 10)
    private String flightIata;

    /** Service date in the departure airport's local time, as the provider reports it. */
    @Column(name = "flight_date", nullable = false)
    private LocalDate flightDate;

    @Column(name = "departure_iata", nullable = false, length = 4)
    private String departureIata;

    @Column(name = "arrival_iata", length = 4)
    private String arrivalIata;

    @Column(name = "airline_iata", length = 3)
    private String airlineIata;

    /** As sent by the provider: scheduled, active, landed, cancelled, incident or diverted. */
    @Column(name = "flight_status", length = 20)
    private String flightStatus;

    @Column(name = "scheduled_departure")
    private Instant scheduledDeparture;

    @Column(name = "estimated_departure")
    private Instant estimatedDeparture;

    @Column(name = "actual_departure")
    private Instant actualDeparture;

    @Column(name = "departure_delay_minutes")
    private Integer departureDelayMinutes;

    @Column(name = "scheduled_arrival")
    private Instant scheduledArrival;

    @Column(name = "estimated_arrival")
    private Instant estimatedArrival;

    @Column(name = "actual_arrival")
    private Instant actualArrival;

    @Column(name = "arrival_delay_minutes")
    private Integer arrivalDelayMinutes;

    @Column(name = "departure_timezone", length = 64)
    private String departureTimezone;

    @Column(name = "arrival_timezone", length = 64)
    private String arrivalTimezone;

    @Column(name = "aircraft_registration", length = 16)
    private String aircraftRegistration;

    @Column(name = "aircraft_icao24", length = 6)
    private String aircraftIcao24;

    @Column(name = "aircraft_type", length = 10)
    private String aircraftType;

    /** What could not be read as documented (e.g. a time without a time zone). */
    @Column(name = "warnings", length = 1000)
    private String warnings;

    @Column(name = "first_retrieved_at", nullable = false)
    private Instant firstRetrievedAt;

    /** When the row was last refreshed from the provider. */
    @Column(name = "retrieved_at", nullable = false)
    private Instant retrievedAt;

    @PrePersist
    void assignId() {
        if (statusId == null) {
            statusId = UUID.randomUUID();
        }
    }

    /** The provider marks the flight as finished: its times will not change any more. */
    public boolean finished() {
        return flightStatus != null && switch (flightStatus) {
            case "landed", "cancelled", "diverted" -> true;
            default -> false;
        };
    }
}
