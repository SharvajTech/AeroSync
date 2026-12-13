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

import java.time.Instant;

/**
 * An airport involved in a shared disruption (Flyway V5), with the smallest
 * propagation hop at which it is reached. Decides who sees the disruption and
 * where local resolution proposals are generated.
 */
@Entity
@Table(name = "disruption_airports",
        uniqueConstraints = @UniqueConstraint(name = "uk_disruption_airports",
                columnNames = {"disruption_id", "airport_code"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DisruptionAirport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "disruption_id", nullable = false)
    private Long disruptionId;

    @Column(name = "airport_code", nullable = false, length = 3)
    private String airportCode;

    @Column(name = "hop", nullable = false)
    private Integer hop;

    @Enumerated(EnumType.STRING)
    @Column(name = "involvement", nullable = false, length = 30)
    private Involvement involvement;

    @Column(name = "affected_flights", nullable = false)
    private Integer affectedFlights;

    @Column(name = "max_expected_delay_minutes")
    private Integer maxExpectedDelayMinutes;

    @Enumerated(EnumType.STRING)
    @Column(name = "proposal_status", nullable = false, length = 20)
    private ProposalGenerationStatus proposalStatus;

    @Column(name = "proposal_note", length = 500)
    private String proposalNote;

    /** Assumptions the current proposals of this airport were generated from. */
    @Column(name = "basis_fingerprint", length = 64)
    private String basisFingerprint;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public enum Involvement {
        /** Where the disrupted flight departs. */
        ORIGIN,
        /** Affected flights depart here. */
        DEPARTURES,
        /** Affected flights arrive here. */
        ARRIVALS,
        DEPARTURES_AND_ARRIVALS;

        public Involvement merge(Involvement other) {
            if (this == other || other == null) {
                return this;
            }
            if (this == ORIGIN || other == ORIGIN) {
                return ORIGIN;
            }
            return DEPARTURES_AND_ARRIVALS;
        }
    }

    public enum ProposalGenerationStatus {
        PENDING, GENERATED, NONE_NEEDED, FAILED
    }
}
