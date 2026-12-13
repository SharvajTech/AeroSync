import { getJson, postJson } from './client';

// ── Aviationstack flight status (GET /api/flight-status) ────────────────────

/** One flight as Aviationstack reported it. Times are UTC instants; unreported fields are absent. */
export interface FlightStatusRecord {
  flight_date: string;
  departure_iata: string;
  arrival_iata?: string;
  airline_iata?: string;
  flight_status?: string;
  scheduled_departure?: string;
  estimated_departure?: string;
  actual_departure?: string;
  departure_delay_minutes?: number;
  scheduled_arrival?: string;
  estimated_arrival?: string;
  actual_arrival?: string;
  arrival_delay_minutes?: number;
  departure_timezone?: string;
  arrival_timezone?: string;
  aircraft_registration?: string;
  aircraft_type?: string;
  warnings?: string;
  first_retrieved_at: string;
  retrieved_at: string;
}

export interface FlightStatusLookup {
  flight_iata: string;
  requested_date?: string;
  data_source: string;
  /** PROVIDER: asked now; CACHE: stored answer. */
  source: 'PROVIDER' | 'CACHE';
  retrieved_at?: string;
  /** False for viewers: they read stored status only (provider requests use the monthly budget). */
  provider_callable: boolean;
  records: FlightStatusRecord[];
  notes?: string[];
}

// ── Real-world evaluation (/api/evaluation) ─────────────────────────────────

export type OutcomeStatus = 'PENDING' | 'LABELLED' | 'CANCELLED' | 'UNAVAILABLE';

export interface Evaluation {
  evaluation_id: string;
  flight_iata: string;
  flight_date: string;
  departure_iata: string;
  arrival_iata: string;
  scheduled_departure: string;
  predicted_at: string;
  model_name: string;
  model_version: string;
  delay_probability: number;
  decision_threshold: number;
  predicted_delayed: boolean;
  features: Record<string, string | number>;
  feature_provenance: Record<string, string>;
  /** Per input: why this value was used (exact imputation reason). Absent for predictions recorded before V7. */
  feature_notes?: Record<string, string>;
  /** IANA zone of the departure airport; absent when unknown (times are then shown in UTC). */
  departure_timezone?: string;
  imputed_feature_count: number;
  schedule_source: string;
  schedule_retrieved_at: string;
  outcome_status: OutcomeStatus;
  actual_departure?: string;
  actual_delay_minutes?: number;
  actual_delayed?: boolean;
  delay_threshold_minutes: number;
  provider_delay_minutes?: number;
  outcome_source?: string;
  outcome_retrieved_at?: string;
  outcome_attempts: number;
  outcome_note?: string;
  created_by: string;
}

export interface ConfusionMatrix {
  true_positive: number;
  false_positive: number;
  true_negative: number;
  false_negative: number;
}

/** Which predictions a summary covers. */
export type InputsFilter = 'ALL' | 'OBSERVED_ONLY' | 'WITH_IMPUTED';

/** Sample counts of one input group (always reported for all three groups). */
export interface InputGroupCount {
  inputs: InputsFilter;
  predictions: number;
  labelled: number;
  delayed: number;
  on_time: number;
  pending: number;
  missing_labels: number;
  sufficient: boolean;
}

/** Rates are null when withheld (too few labels) or undefined (zero denominator). */
export interface EvaluationSummary {
  predictions: number;
  labelled: number;
  pending: number;
  cancelled: number;
  unavailable: number;
  missing_labels: number;
  sufficient: boolean;
  min_labels_for_metrics: number;
  min_per_class_for_auc: number;
  confusion: ConfusionMatrix;
  accuracy: number | null;
  precision: number | null;
  recall: number | null;
  f1: number | null;
  roc_auc: number | null;
  brier_score: number | null;
  base_rate: number | null;
  mean_predicted_probability: number | null;
  with_imputed_inputs: number;
  delay_threshold_minutes: number;
  decision_threshold: number;
  regression_metrics: string;
  model_versions: string[];
  inputs: InputsFilter;
  groups: InputGroupCount[];
  /** The minimum-sample rule in words. */
  sample_requirement: string;
  notes: string[];
}

/** GET /api/evaluation/model-scope: what the deployed model can encode. */
export interface ModelScope {
  model_airports: string[];
  model_aircraft_types: string[];
  delay_threshold_minutes: number;
  decision_threshold: number;
}

/** The exact flight instance a prediction is recorded for (taken from a lookup result, never from the form). */
export interface PredictionTarget {
  flight_iata: string;
  flight_date: string;
  departure_iata: string;
}

export interface ReconcileResult {
  due: number;
  lookups: number;
  labelled: number;
  cancelled: number;
  unavailable: number;
  still_pending: number;
  notes: string[];
}

export const evaluationApi = {
  /** GET /api/flight-status?flight=&date= */
  flightStatus(flight: string, date?: string | null): Promise<FlightStatusLookup> {
    return getJson<FlightStatusLookup>('/api/flight-status', { flight, date: date || undefined });
  },

  /** POST /api/evaluation/predictions — records a pre-departure prediction of one flight instance (operations roles). */
  predict(target: PredictionTarget): Promise<Evaluation> {
    return postJson<Evaluation>('/api/evaluation/predictions', {
      flight_iata: target.flight_iata,
      flight_date: target.flight_date,
      departure_iata: target.departure_iata,
    });
  },

  /** GET /api/evaluation/model-scope — the airports and aircraft types the model was trained on. */
  modelScope(): Promise<ModelScope> {
    return getJson<ModelScope>('/api/evaluation/model-scope');
  },

  /** GET /api/evaluation/predictions — flights at the user's airports, newest first. */
  predictions(): Promise<Evaluation[]> {
    return getJson<Evaluation[]>('/api/evaluation/predictions');
  },

  /** GET /api/evaluation/summary — aggregate counts and metrics, optionally of one input group. */
  summary(modelVersion?: string | null, inputs: InputsFilter = 'ALL'): Promise<EvaluationSummary> {
    return getJson<EvaluationSummary>('/api/evaluation/summary', {
      model_version: modelVersion || undefined,
      inputs: inputs === 'ALL' ? undefined : inputs,
    });
  },

  /** POST /api/evaluation/reconcile — fetch outcomes now (operations roles). */
  reconcile(): Promise<ReconcileResult> {
    return postJson<ReconcileResult>('/api/evaluation/reconcile');
  },
};
