package com.aerosync.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One flight reached by a shared disruption through the connected-flight graph
 * (Flyway V5). Hop 0 is the disrupted flight; {@code airportCode} is the
 * departure airport, whose operators decide for the flight.
 */
@Entity
@Table(name = "disruption_propagations",
        uniqueConstraints = @UniqueConstraint(name = "uk_disruption_propagations",
                columnNames = {"disruption_id", "flight_id"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DisruptionPropagation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "disruption_id", nullable = false)
    private Long disruptionId;

    @Column(name = "flight_id", nullable = false)
    private UUID flightId;

    @Column(name = "flight_number", nullable = false, length = 10)
    private String flightNumber;

    @Column(name = "airport_code", nullable = false, length = 3)
    private String airportCode;

    @Column(name = "arrival_airport_code", nullable = false, length = 3)
    private String arrivalAirportCode;

    @Column(name = "hop", nullable = false)
    private Integer hop;

    @Column(name = "parent_flight_id")
    private UUID parentFlightId;

    @Column(name = "via_dependency_id")
    private UUID viaDependencyId;

    @Enumerated(EnumType.STRING)
    @Column(name = "dependency_type", length = 32)
    private DependencyType dependencyType;

    /** Flight ids from the disrupted flight to this one. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "path", nullable = false)
    private List<String> path;

    @Column(name = "path_impact_weight", nullable = false)
    private Double pathImpactWeight;

    /** Time the connection can absorb (null when not time-based). */
    @Column(name = "slack_minutes")
    private Integer slackMinutes;

    @Column(name = "expected_delay_minutes", nullable = false)
    private Integer expectedDelayMinutes;

    @Column(name = "flight_status", length = 20)
    private String flightStatus;

    @Column(name = "impact_note", length = 300)
    private String impactNote;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
