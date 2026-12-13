package com.aerosync.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Audit record of one decision on a resolution proposal (Flyway V5). Never updated or deleted. */
@Entity
@Table(name = "proposal_decisions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProposalDecision {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "proposal_id", nullable = false)
    private Long proposalId;

    @Column(name = "disruption_id", nullable = false)
    private Long disruptionId;

    @Column(name = "airport_code", nullable = false, length = 3)
    private String airportCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "decision", nullable = false, length = 20)
    private ProposalStatus decision;

    /** Username, or SYSTEM for automatic supersession. */
    @Column(name = "actor", nullable = false, length = 64)
    private String actor;

    @Column(name = "reason", length = 1000)
    private String reason;

    /** Proposal version the decision was made on. */
    @Column(name = "proposal_version", nullable = false)
    private Long proposalVersion;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}
