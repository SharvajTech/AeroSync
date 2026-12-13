import type { Evaluation, EvaluationSummary, InputsFilter, OutcomeStatus } from '../api/evaluation';
import type { Tone } from './format';

/** A rate as a percentage, or the reason it is not shown. */
export function rate(value: number | null | undefined, summary: Pick<EvaluationSummary, 'sufficient'>): string {
  if (!summary.sufficient) return 'Withheld';
  if (value === null || value === undefined || Number.isNaN(value)) return 'Undefined';
  return `${(value * 100).toFixed(1)} %`;
}

/** A score in 0..1 with three decimals (ROC-AUC, Brier), or why it is not shown. */
export function score(value: number | null | undefined, summary: Pick<EvaluationSummary, 'sufficient'>): string {
  if (!summary.sufficient) return 'Withheld';
  if (value === null || value === undefined || Number.isNaN(value)) return 'Not computed';
  return value.toFixed(3);
}

export function probability(value: number): string {
  return `${Math.round(value * 100)} %`;
}

const OUTCOME_LABELS: Record<OutcomeStatus, string> = {
  PENDING: 'Waiting for outcome',
  LABELLED: 'Outcome known',
  CANCELLED: 'Cancelled (no label)',
  UNAVAILABLE: 'No outcome (no label)',
};

export function outcomeLabel(status: OutcomeStatus): string {
  return OUTCOME_LABELS[status] ?? status;
}

export function outcomeTone(e: Pick<Evaluation, 'outcome_status' | 'actual_delayed' | 'predicted_delayed'>): Tone {
  if (e.outcome_status !== 'LABELLED') return e.outcome_status === 'PENDING' ? 'info' : 'neutral';
  return e.actual_delayed === e.predicted_delayed ? 'success' : 'danger';
}

/** "27 min late (delayed)", "3 min early (on time)", or what is missing. */
export function actualDelayLabel(e: Pick<Evaluation, 'outcome_status' | 'actual_delay_minutes' | 'actual_delayed' | 'delay_threshold_minutes'>): string {
  if (e.outcome_status !== 'LABELLED' || e.actual_delay_minutes === undefined || e.actual_delay_minutes === null) {
    return '—';
  }
  const minutes = e.actual_delay_minutes;
  const when = minutes >= 0 ? `${minutes} min late` : `${-minutes} min early`;
  return `${when} (${e.actual_delayed ? `delayed, ≥ ${e.delay_threshold_minutes} min` : 'on time'})`;
}

const PROVENANCE_LABELS: Record<string, string> = {
  SCHEDULE: 'Schedule',
  REFERENCE_DATA: 'Reference data',
  OBSERVED_WEATHER: 'Observed weather',
  ML_SERVICE_LIVE_WEATHER: 'Live weather (prediction service)',
  PROVIDER: 'Flight-status provider',
  IMPUTED_TRAINING_MEDIAN: 'Imputed (training median)',
  IMPUTED_DEFAULT: 'Imputed (default)',
};

export function provenanceLabel(source: string): string {
  return PROVENANCE_LABELS[source] ?? source;
}

export function isImputed(source: string): boolean {
  return source.startsWith('IMPUTED');
}

/** "Not reported" rather than an empty cell, so a missing value is never read as zero. */
export function reported<T>(value: T | null | undefined, format: (v: T) => string = String): string {
  return value === null || value === undefined ? 'Not reported' : format(value);
}

const FLIGHT_IATA = /^[A-Z0-9]{2}[0-9]{1,4}[A-Z]?$/;

/** Same rule as the backend: an IATA flight number such as AI101 or 6E2134. */
export function normalizeFlightIata(input: string): string | null {
  const value = input.trim().replace(/\s+/g, '').toUpperCase();
  return FLIGHT_IATA.test(value) ? value : null;
}

// ── Time zones ──────────────────────────────────────────────────────────────

/** True for an IANA zone the browser knows. */
export function isKnownZone(zone: string | null | undefined): zone is string {
  if (!zone) return false;
  try {
    new Intl.DateTimeFormat('en-GB', { timeZone: zone });
    return true;
  } catch {
    return false;
  }
}

export interface ZonedTime {
  /** "18 Nov 09:35" in the zone. */
  text: string;
  /** "GMT", "EST", "GMT+5:30" … or "UTC" when the airport's zone is unknown. */
  zoneLabel: string;
  /** The IANA zone used ("UTC" when unknown). */
  zone: string;
  /** False when no airport zone was known and UTC is shown instead. */
  local: boolean;
}

/**
 * An instant shown in an airport's time zone with an explicit label. The
 * stored value stays the UTC instant; nothing is assumed when the zone is
 * unknown (UTC is shown and labelled as such).
 */
export function zonedTime(instant: string | null | undefined, zone: string | null | undefined): ZonedTime | null {
  if (!instant) return null;
  const date = new Date(instant);
  if (Number.isNaN(date.getTime())) return null;
  const local = isKnownZone(zone);
  const timeZone = local ? zone : 'UTC';
  const parts = new Intl.DateTimeFormat('en-GB', {
    day: '2-digit', month: 'short', hour: '2-digit', minute: '2-digit', hour12: false, timeZone, timeZoneName: 'short',
  }).formatToParts(date);
  const part = (type: Intl.DateTimeFormatPartTypes) => parts.find((p) => p.type === type)?.value ?? '';
  const hour = part('hour') === '24' ? '00' : part('hour');
  return {
    text: `${part('day')} ${part('month')} ${hour}:${part('minute')}`,
    zoneLabel: local ? part('timeZoneName') : 'UTC',
    zone: timeZone,
    local,
  };
}

/** "18 Nov 09:35 GMT+5:30 (Asia/Kolkata)", "18 Nov 04:05 UTC (airport time zone unknown)", or "Not reported". */
export function zonedLabel(instant: string | null | undefined, zone: string | null | undefined): string {
  const t = zonedTime(instant, zone);
  if (!t) return 'Not reported';
  return t.local ? `${t.text} ${t.zoneLabel} (${t.zone})` : `${t.text} UTC (airport time zone unknown)`;
}

/** "2 h 05 min before departure" (or "after", which the backend never stores). */
export function leadTime(predictedAt: string, scheduledDeparture: string): string {
  const minutes = Math.round((new Date(scheduledDeparture).getTime() - new Date(predictedAt).getTime()) / 60000);
  if (!Number.isFinite(minutes)) return '';
  const abs = Math.abs(minutes);
  const text = abs >= 60 ? `${Math.floor(abs / 60)} h ${String(abs % 60).padStart(2, '0')} min` : `${abs} min`;
  return `${text} ${minutes >= 0 ? 'before' : 'after'} departure`;
}

// ── Model inputs and where they came from ───────────────────────────────────

export type InputCategory = 'Observed' | 'Provider-sourced' | 'Reference data' | 'Imputed';

/** Category of a provenance tag (as stored by the backend). */
export function inputCategory(source: string): InputCategory {
  if (isImputed(source)) return 'Imputed';
  if (source === 'OBSERVED_WEATHER' || source === 'ML_SERVICE_LIVE_WEATHER') return 'Observed';
  if (source === 'REFERENCE_DATA') return 'Reference data';
  return 'Provider-sourced';   // SCHEDULE and PROVIDER: the flight-status provider's schedule and aircraft data
}

const INPUT_LABELS: Record<string, string> = {
  departure_hour: 'Departure hour (local)',
  day_of_week: 'Day of week (Mon = 0)',
  month: 'Month',
  origin_airport: 'Origin airport',
  destination_airport: 'Destination airport',
  route_distance_km: 'Route distance (km)',
  weather_score: 'Weather score',
  crew_duty_hours: 'Crew duty hours',
  historical_delay_rate: 'Historical delay rate',
  aircraft_age: 'Aircraft age (years)',
  gate_turnaround_mins: 'Gate turnaround (min)',
  aircraft_type: 'Aircraft type',
};

export function inputLabel(feature: string): string {
  return INPUT_LABELS[feature] ?? feature;
}

/**
 * General reasons, used only for predictions recorded before the backend
 * stored a reason per input (V7). They describe why AeroSync imputes the
 * input, not anything about that flight.
 */
const GENERAL_IMPUTATION_REASONS: Record<string, string> = {
  crew_duty_hours: 'No real crew data; training median used',
  historical_delay_rate: 'No real route-history source; training median used',
  aircraft_age: 'Aircraft age unavailable; training median used',
  gate_turnaround_mins: 'Gate turnaround unavailable; training median used',
  weather_score: 'No weather observation at prediction time; training median used',
  aircraft_type: 'Provider aircraft type missing or unknown to the model; fallback used',
};

export interface InputRow {
  feature: string;
  label: string;
  value: string;
  source: string;
  category: InputCategory;
  reason: string;
}

/** One row per model input: the value sent, its source, its category and why that value was used. */
export function inputRows(e: Pick<Evaluation, 'features' | 'feature_provenance' | 'feature_notes'>): InputRow[] {
  return Object.entries(e.feature_provenance).map(([feature, source]) => {
    const value = e.features[feature];
    const stored = e.feature_notes?.[feature];
    let reason: string;
    if (stored) {
      reason = stored;
    } else if (isImputed(source) && GENERAL_IMPUTATION_REASONS[feature]) {
      reason = `${GENERAL_IMPUTATION_REASONS[feature]} (general reason: recorded before reasons were stored)`;
    } else {
      reason = 'Not stored for this prediction';
    }
    return {
      feature,
      label: inputLabel(feature),
      value: value === undefined || value === null ? 'Not recorded' : String(value),
      source: provenanceLabel(source),
      category: inputCategory(source),
      reason,
    };
  });
}

// ── Service errors ──────────────────────────────────────────────────────────

export type FailingService = 'ml' | 'provider' | 'request' | 'backend';

export interface ServiceError {
  service: FailingService;
  title: string;
  detail: string;
  /** Repeating the same action now can succeed (a transient failure). */
  retryable: boolean;
}

interface ErrorLike {
  status?: number | null;
  code?: string | null;
  kind?: string;
  message?: string;
}

const PROVIDER_TITLES: Record<string, [string, boolean]> = {
  provider_unavailable: ['Flight-status provider (Aviationstack) unavailable', true],
  provider_invalid_response: ['Flight-status provider (Aviationstack) sent an unusable answer', true],
  provider_rate_limited: ['Aviationstack rate limit reached', false],
  provider_blocked: ['Aviationstack requests paused', false],
  provider_budget_exhausted: ['Aviationstack monthly budget used', false],
  provider_quota_exhausted: ['Aviationstack monthly quota used', false],
  provider_unauthorized: ['Aviationstack rejected the API key', false],
  provider_plan_restricted: ['Not included in the Aviationstack plan', false],
  provider_rejected: ['Aviationstack rejected the request', false],
};

/**
 * Says which service failed — the ML prediction service, the flight-status
 * provider, or the request itself — so the two outages are never confused.
 */
export function serviceError(error: unknown): ServiceError {
  const e = (typeof error === 'object' && error !== null ? error : {}) as ErrorLike;
  const detail = e.message ?? String(error);
  const code = e.code ?? null;
  if (code === 'model_unavailable') {
    return { service: 'ml', title: 'Prediction service (ML) unavailable — nothing was recorded', detail, retryable: true };
  }
  if (code && PROVIDER_TITLES[code]) {
    const [title, retryable] = PROVIDER_TITLES[code];
    return { service: 'provider', title, detail, retryable };
  }
  if (code === 'ambiguous_flight') {
    return { service: 'request', title: 'Choose the exact flight', detail, retryable: false };
  }
  if (code === 'already_recorded') {
    return { service: 'request', title: 'Already recorded', detail, retryable: false };
  }
  if (code === 'not_available') {
    return { service: 'request', title: 'Not available', detail, retryable: false };
  }
  if (e.kind === 'bad_request') return { service: 'request', title: 'Invalid request', detail, retryable: false };
  if (e.kind === 'forbidden') return { service: 'request', title: 'Not authorized', detail, retryable: false };
  if (e.kind === 'network' || e.kind === 'timeout') {
    return { service: 'backend', title: 'Backend unreachable', detail, retryable: true };
  }
  if (e.status === 503 || e.kind === 'server') {
    return { service: 'backend', title: 'Backend error', detail, retryable: true };
  }
  return { service: 'backend', title: 'Request failed', detail, retryable: false };
}

export interface ServiceNotice {
  service: 'ml' | 'provider';
  title: string;
  detail: string;
}

interface StatusLike {
  ml_service?: { status: 'UP' | 'DOWN'; detail?: string };
  feeds?: { feed: string; data_source: string; status: string; last_error?: string }[];
}

/** Outages that affect new predictions, from GET /api/system/status (recorded data is unaffected). */
export function serviceNotices(status: StatusLike | null | undefined): ServiceNotice[] {
  if (!status) return [];
  const notices: ServiceNotice[] = [];
  if (status.ml_service?.status === 'DOWN') {
    notices.push({
      service: 'ml',
      title: 'Prediction service (ML) unavailable',
      detail: `${status.ml_service.detail ?? 'The ML service does not answer'}. New predictions cannot be recorded; `
        + 'recorded predictions and outcomes below are unaffected.',
    });
  }
  const feed = status.feeds?.find((f) => f.data_source === 'AVIATIONSTACK');
  if (feed && ['DISABLED', 'UNCONFIGURED', 'RATE_LIMITED', 'FAILING'].includes(feed.status)) {
    const what = feed.status === 'RATE_LIMITED' ? 'paused' : feed.status === 'FAILING' ? 'failing' : 'not available';
    notices.push({
      service: 'provider',
      title: `Flight-status provider (Aviationstack) ${what}`,
      detail: `${feed.last_error ?? feed.status}. Lookups that need a new request and outcome fetching wait; `
        + 'stored statuses and recorded predictions stay visible.',
    });
  }
  return notices;
}

export const INPUTS_FILTER_LABELS: Record<InputsFilter, string> = {
  ALL: 'All predictions',
  OBSERVED_ONLY: 'Fully observed inputs only',
  WITH_IMPUTED: 'With imputed inputs only',
};
