-- ============================================================================
-- AeroSync - external flight status (Aviationstack) and real-world
-- evaluation of the delay model (PostgreSQL).
--
-- Two new tables; nothing existing is altered, dropped or deleted.
--   * external_flight_status: what an external flight-status provider
--     reported for one flight on one date, with when it was retrieved.
--   * prediction_evaluations: a prediction made BEFORE departure with the
--     deployed model, and the actual outcome fetched AFTER the flight.
--
-- The evaluation store is deliberately separate from the model's training
-- data (aerosync-ml/data/flight_data.csv): nothing here is read by the
-- training pipeline and nothing in the training data is changed.
-- All timestamps are TIMESTAMPTZ written as UTC instants.
-- ============================================================================

CREATE TABLE external_flight_status (
    status_id               UUID          NOT NULL,
    data_source             VARCHAR(40)   NOT NULL,
    flight_iata             VARCHAR(10)   NOT NULL,
    flight_date             DATE          NOT NULL,
    departure_iata          VARCHAR(4)    NOT NULL,
    arrival_iata            VARCHAR(4),
    airline_iata            VARCHAR(3),
    flight_status           VARCHAR(20),
    scheduled_departure     TIMESTAMPTZ,
    estimated_departure     TIMESTAMPTZ,
    actual_departure        TIMESTAMPTZ,
    departure_delay_minutes INTEGER,
    scheduled_arrival       TIMESTAMPTZ,
    estimated_arrival       TIMESTAMPTZ,
    actual_arrival          TIMESTAMPTZ,
    arrival_delay_minutes   INTEGER,
    departure_timezone      VARCHAR(64),
    arrival_timezone        VARCHAR(64),
    aircraft_registration   VARCHAR(16),
    aircraft_icao24         VARCHAR(6),
    aircraft_type           VARCHAR(10),
    warnings                VARCHAR(1000),
    first_retrieved_at      TIMESTAMPTZ   NOT NULL,
    retrieved_at            TIMESTAMPTZ   NOT NULL,
    CONSTRAINT pk_external_flight_status PRIMARY KEY (status_id),
    -- One row per provider, flight number, service date and departure airport: a new lookup updates it.
    CONSTRAINT uk_external_flight_status UNIQUE (data_source, flight_iata, flight_date, departure_iata)
);
CREATE INDEX idx_external_flight_status_lookup ON external_flight_status (flight_iata, flight_date);
COMMENT ON TABLE external_flight_status IS 'Flight status as reported by an external provider (e.g. AVIATIONSTACK), with retrieval time. Missing fields stay NULL.';
COMMENT ON COLUMN external_flight_status.flight_date IS 'Service date in the departure airport''s local time, as reported by the provider.';
COMMENT ON COLUMN external_flight_status.retrieved_at IS 'When this row was last refreshed from the provider.';

CREATE TABLE prediction_evaluations (
    evaluation_id           UUID             NOT NULL,
    flight_iata             VARCHAR(10)      NOT NULL,
    flight_date             DATE             NOT NULL,
    departure_iata          VARCHAR(4)       NOT NULL,
    arrival_iata            VARCHAR(4)       NOT NULL,
    scheduled_departure     TIMESTAMPTZ      NOT NULL,
    predicted_at            TIMESTAMPTZ      NOT NULL,
    model_name              VARCHAR(80)      NOT NULL,
    model_version           VARCHAR(100)     NOT NULL,
    delay_probability       DOUBLE PRECISION NOT NULL,
    decision_threshold      DOUBLE PRECISION NOT NULL,
    predicted_delayed       BOOLEAN          NOT NULL,
    features                JSONB            NOT NULL,
    feature_provenance      JSONB            NOT NULL,
    imputed_feature_count   INTEGER          NOT NULL,
    schedule_source         VARCHAR(40)      NOT NULL,
    schedule_retrieved_at   TIMESTAMPTZ      NOT NULL,
    status_at_prediction    VARCHAR(20),
    outcome_status          VARCHAR(20)      NOT NULL,
    actual_departure        TIMESTAMPTZ,
    actual_delay_minutes    INTEGER,
    actual_delayed          BOOLEAN,
    delay_threshold_minutes INTEGER          NOT NULL,
    provider_delay_minutes  INTEGER,
    outcome_source          VARCHAR(40),
    outcome_retrieved_at    TIMESTAMPTZ,
    outcome_attempts        INTEGER          NOT NULL DEFAULT 0,
    outcome_note            VARCHAR(500),
    created_by              VARCHAR(50)      NOT NULL,
    created_at              TIMESTAMPTZ      NOT NULL,
    updated_at              TIMESTAMPTZ      NOT NULL,
    CONSTRAINT pk_prediction_evaluations PRIMARY KEY (evaluation_id),
    -- One prediction per flight, date, departure airport and model version: the first one counts.
    CONSTRAINT uk_prediction_evaluations UNIQUE (flight_iata, flight_date, departure_iata, model_version),
    CONSTRAINT ck_prediction_evaluations_probability CHECK (delay_probability >= 0 AND delay_probability <= 1),
    -- Leakage guard: a prediction is only valid when it was made before the scheduled departure.
    CONSTRAINT ck_prediction_evaluations_pre_departure CHECK (predicted_at < scheduled_departure),
    CONSTRAINT ck_prediction_evaluations_outcome CHECK (outcome_status IN
        ('PENDING', 'LABELLED', 'CANCELLED', 'UNAVAILABLE'))
);
CREATE INDEX idx_prediction_evaluations_pending ON prediction_evaluations (outcome_status, scheduled_departure);
COMMENT ON TABLE prediction_evaluations IS 'Real-world evaluation of the delay model: pre-departure predictions and post-flight outcomes. Separate from the training data.';
COMMENT ON COLUMN prediction_evaluations.features IS 'The exact model inputs sent, built from pre-departure information only.';
COMMENT ON COLUMN prediction_evaluations.feature_provenance IS 'Per input: SCHEDULE, REFERENCE_DATA, OBSERVED_WEATHER or IMPUTED_TRAINING_MEDIAN.';
COMMENT ON COLUMN prediction_evaluations.actual_delay_minutes IS 'Actual departure minus the scheduled departure known at prediction time.';
