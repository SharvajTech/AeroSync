package com.aerosync.model;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

/**
 * Operational event (Flyway V5): written in the same transaction as the change
 * it describes (transactional outbox). Real-time delivery and replay after a
 * reconnect read from this table; {@code id} is the event id clients resume
 * from. {@code audience} lists the airports allowed to receive it.
 */
@Entity
@Table(name = "operational_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OperationalEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_type", nullable = false, length = 40)
    private String eventType;

    @Column(name = "disruption_id")
    private Long disruptionId;

    @Column(name = "proposal_id")
    private Long proposalId;

    /** Airport where it happened (null for disruption-wide events). */
    @Column(name = "airport_code", length = 3)
    private String airportCode;

    @Column(name = "hop")
    private Integer hop;

    @Column(name = "actor", length = 64)
    private String actor;

    @Column(name = "summary", nullable = false, length = 500)
    private String summary;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false)
    private Map<String, Object> payload;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "operational_event_airports", joinColumns = @JoinColumn(name = "event_id"))
    @Column(name = "airport_code", length = 3)
    private Set<String> audience;
}
