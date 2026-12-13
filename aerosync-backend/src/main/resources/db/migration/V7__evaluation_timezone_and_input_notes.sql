-- Stage 6.1: the departure airport's time zone and the reason behind each model input, stored with every
-- real-world evaluation. Existing rows and every stored UTC timestamp are left as they are.

ALTER TABLE prediction_evaluations ADD COLUMN departure_timezone VARCHAR(64);
ALTER TABLE prediction_evaluations ADD COLUMN feature_notes JSONB;

-- Existing evaluations: take the time zone the provider reported for the same flight, date and departure airport
-- (at most one row: external_flight_status is unique on these columns). Rows without one stay NULL and are shown
-- in UTC with an explicit label; no zone is assumed.
UPDATE prediction_evaluations
SET departure_timezone = (
    SELECT s.departure_timezone
    FROM external_flight_status s
    WHERE s.data_source = prediction_evaluations.schedule_source
      AND s.flight_iata = prediction_evaluations.flight_iata
      AND s.flight_date = prediction_evaluations.flight_date
      AND s.departure_iata = prediction_evaluations.departure_iata)
WHERE departure_timezone IS NULL;

COMMENT ON COLUMN prediction_evaluations.departure_timezone IS 'IANA time zone of the departure airport used for the schedule-derived inputs and for display. Timestamps stay UTC.';
COMMENT ON COLUMN prediction_evaluations.feature_notes IS 'Per input: why this value was used (for example the exact reason an input was imputed). NULL for rows recorded before V7.';
