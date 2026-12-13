-- ============================================================================
-- AeroSync - durable per-month request counter of external providers with a
-- monthly allowance (Aviationstack).
--
-- One row per provider and calendar month (UTC). A request is reserved here,
-- in its own committed transaction, before it is sent: the conditional
-- UPDATE ... WHERE requests < budget is atomic across backend instances, and
-- a later failure cannot leave a sent request uncounted.
-- Additive only: nothing existing is altered, dropped or deleted.
-- ============================================================================

CREATE TABLE provider_request_counts (
    counter_key  VARCHAR(80)  NOT NULL,
    data_source  VARCHAR(40)  NOT NULL,
    period_start DATE         NOT NULL,
    requests     INTEGER      NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_provider_request_counts PRIMARY KEY (counter_key),
    CONSTRAINT ck_provider_request_counts_requests CHECK (requests >= 0)
);
COMMENT ON TABLE provider_request_counts IS 'Requests sent (or about to be sent) to a provider per calendar month (UTC); enforces the monthly budget.';
COMMENT ON COLUMN provider_request_counts.period_start IS 'First day (UTC) of the month counted.';
