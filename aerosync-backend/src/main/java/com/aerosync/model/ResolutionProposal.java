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
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A resolution proposal for one airport affected by a shared disruption
 * (Flyway V5). Only an operations controller of {@code airportCode} may accept,
 * reject or apply it. {@code version} is the optimistic-lock version clients
 * send back with their decision.
 */
@Entity
@Table(name = "resolution_proposals",
        uniqueConstraints = @UniqueConstraint(name = "uk_resolution_proposals_action",
                columnNames = {"disruption_id", "airport_code", "basis_fingerprint", "action_key"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResolutionProposal {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "disruption_id", nullable = false)
    private Long disruptionId;

    @Column(name = "airport_code", nullable = false, length = 3)
    private String airportCode;

    @Column(name = "hop", nullable = false)
    private Integer hop;

    /** 1 for the first set generated at this airport, +1 each time the assumptions change. */
    @Column(name = "revision", nullable = false)
    private Integer revision;

    @Enumerated(EnumType.STRING)
    @Column(name = "action_type", nullable = false, length = 32)
    private ProposalActionType actionType;

    /** Identity of the action under one set of assumptions (de-duplication). */
    @Column(name = "action_key", nullable = false, length = 200)
    private String actionKey;

    @Column(name = "title", nullable = false, length = 200)
    private String title;

    @Column(name = "reason", nullable = false, length = 1000)
    private String reason;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "affected_flight_ids", nullable = false)
    private List<String> affectedFlightIds;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "expected_impact", nullable = false)
    private Map<String, Object> expectedImpact;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "trade_offs", nullable = false)
    private List<String> tradeOffs;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "constraints_checked", nullable = false)
    private List<Map<String, Object>> constraintsChecked;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "upstream_decisions", nullable = false)
    private List<Map<String, Object>> upstreamDecisions;

    /** Machine-readable effect; used for execution and as an assumption downstream once accepted. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "planned_changes", nullable = false)
    private Map<String, Object> plannedChanges;

    /** False: advisory only (AeroSync cannot carry it out; the operator does it outside). */
    @Column(name = "executable", nullable = false)
    private Boolean executable;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ProposalStatus status;

    @Column(name = "basis_fingerprint", nullable = false, length = 64)
    private String basisFingerprint;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(name = "decided_by", length = 64)
    private String decidedBy;

    @Column(name = "decision_reason", length = 1000)
    private String decisionReason;

    @Column(name = "executed_at")
    private Instant executedAt;

    @Column(name = "executed_by", length = 64)
    private String executedBy;

    @Column(name = "superseded_at")
    private Instant supersededAt;

    @Column(name = "superseded_reason", length = 500)
    private String supersededReason;

    /** Accepted or executed: its planned changes are an operational assumption downstream. */
    public boolean isInEffect() {
        return status == ProposalStatus.ACCEPTED || status == ProposalStatus.EXECUTED;
    }
}
