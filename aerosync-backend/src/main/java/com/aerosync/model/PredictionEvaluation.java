package com.aerosync.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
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
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/**
 * One real-world evaluation of the delay model (table
 * {@code prediction_evaluations}): a prediction made before departure from
 * pre-departure information only, and the actual outcome fetched after the
 * flight. Kept apart from the model's training data, which it never changes.
 */
@Entity
@Table(name = "prediction_evaluations", uniqueConstraints = @UniqueConstraint(name = "uk_prediction_evaluations",
        columnNames = {"flight_iata", "flight_date", "departure_iata", "model_version"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PredictionEvaluation {

    public enum OutcomeStatus {
        /** Waiting for the actual departure. */
        PENDING,
        /** Actual departure known: the prediction has a label. */
        LABELLED,
        /** The flight was cancelled: no departure delay exists (excluded from metrics). */
        CANCELLED,
        /** No actual departure could be obtained (excluded from metrics, counted as a missing label). */
        UNAVAILABLE
    }

    @Id
    @Column(name = "evaluation_id", nullable = false, updatable = false)
    private UUID evaluationId;

    @Column(name = "flight_iata", nullable = false, length = 10)
    private String flightIata;

    @Column(name = "flight_date", nullable = false)
    private LocalDate flightDate;

    @Column(name = "departure_iata", nullable = false, length = 4)
    private String departureIata;

    @Column(name = "arrival_iata", nullable = false, length = 4)
    private String arrivalIata;

    /** Scheduled departure known at prediction time; the actual delay is measured against it. */
    @Column(name = "scheduled_departure", nullable = false)
    private Instant scheduledDeparture;

    @Column(name = "predicted_at", nullable = false)
    private Instant predictedAt;

    @Column(name = "model_name", nullable = false, length = 80)
    private String modelName;

    @Column(name = "model_version", nullable = false, length = 100)
    private String modelVersion;

    @Column(name = "delay_probability", nullable = false)
    private double delayProbability;

    @Column(name = "decision_threshold", nullable = false)
    private double decisionThreshold;

    @Column(name = "predicted_delayed", nullable = false)
    private boolean predictedDelayed;

    /** The exact model inputs sent. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "features", nullable = false)
    private Map<String, Object> features;

    /** Per input: where its value came from. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "feature_provenance", nullable = false)
    private Map<String, Object> featureProvenance;

    /** Per input: why this value was used (exact imputation reason, observation time, ...). Null before V7. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "feature_notes")
    private Map<String, Object> featureNotes;

    /** IANA time zone of the departure airport (provider's, else reference data); null when unknown (pre-V7). */
    @Column(name = "departure_timezone", length = 64)
    private String departureTimezone;

    @Column(name = "imputed_feature_count", nullable = false)
    private int imputedFeatureCount;

    @Column(name = "schedule_source", nullable = false, length = 40)
    private String scheduleSource;

    @Column(name = "schedule_retrieved_at", nullable = false)
    private Instant scheduleRetrievedAt;

    /** The provider's flight status when the prediction was made (always "scheduled"). */
    @Column(name = "status_at_prediction", length = 20)
    private String statusAtPrediction;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome_status", nullable = false, length = 20)
    private OutcomeStatus outcomeStatus;

    @Column(name = "actual_departure")
    private Instant actualDeparture;

    /** Actual departure minus {@link #scheduledDeparture}. */
    @Column(name = "actual_delay_minutes")
    private Integer actualDelayMinutes;

    @Column(name = "actual_delayed")
    private Boolean actualDelayed;

    @Column(name = "delay_threshold_minutes", nullable = false)
    private int delayThresholdMinutes;

    /** The provider's own departure delay figure, for comparison only (not the label). */
    @Column(name = "provider_delay_minutes")
    private Integer providerDelayMinutes;

    @Column(name = "outcome_source", length = 40)
    private String outcomeSource;

    @Column(name = "outcome_retrieved_at")
    private Instant outcomeRetrievedAt;

    @Column(name = "outcome_attempts", nullable = false)
    private int outcomeAttempts;

    @Column(name = "outcome_note", length = 500)
    private String outcomeNote;

    @Column(name = "created_by", nullable = false, length = 50)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    void assignId() {
        if (evaluationId == null) {
            evaluationId = UUID.randomUUID();
        }
    }
}
