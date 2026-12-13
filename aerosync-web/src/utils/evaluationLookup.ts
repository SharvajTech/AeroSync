import type { Evaluation, FlightStatusLookup, FlightStatusRecord, PredictionTarget } from '../api/evaluation';
import { normalizeFlightIata } from './evaluation';

// ── Flight lookup state ─────────────────────────────────────────────────────
//
// One reducer owns the lookup card so that a result can never outlive the
// request it belongs to: every submit clears the previous result, error and
// messages first; an invalid entry clears them too; a submit while a lookup is
// running is ignored; and an answer that arrives for an older request is
// dropped.

export type LookupPhase = 'idle' | 'loading' | 'success' | 'error';

export interface LookupMessage {
  tone: 'success' | 'error';
  title: string;
  detail: string;
  /** The record attempt can be repeated as it is (the failure was a transient service problem). */
  retryable?: boolean;
}

export interface LookupState {
  phase: LookupPhase;
  /** Normalized flight of the current (or last) request; null after an invalid entry. */
  flight: string | null;
  date: string | null;
  /** Increases with every submit; answers for another request id are ignored. */
  requestId: number;
  lookup: FlightStatusLookup | null;
  error: unknown;
  inputError: string | null;
  /** Key ({@link recordKey}) of the record chosen for a prediction. */
  selected: string | null;
  recording: boolean;
  message: LookupMessage | null;
}

export type LookupAction =
  | { type: 'submit'; flight: string; date: string }
  | { type: 'retry' }
  | { type: 'resolved'; requestId: number; lookup: FlightStatusLookup; recorded?: Evaluation[]; now?: number;
    modelAirports?: readonly string[] }
  | { type: 'failed'; requestId: number; error: unknown }
  | { type: 'select'; key: string }
  | { type: 'record-start' }
  | { type: 'record-done'; message: LookupMessage }
  | { type: 'record-failed'; message: LookupMessage };

export const INITIAL_LOOKUP: LookupState = {
  phase: 'idle',
  flight: null,
  date: null,
  requestId: 0,
  lookup: null,
  error: undefined,
  inputError: null,
  selected: null,
  recording: false,
  message: null,
};

export const INVALID_FLIGHT = 'Enter an IATA flight number such as AI101';

export function lookupReducer(state: LookupState, action: LookupAction): LookupState {
  switch (action.type) {
    case 'submit': {
      if (state.phase === 'loading' || state.recording) return state;   // no duplicate submissions
      const flight = normalizeFlightIata(action.flight);
      const cleared = { ...INITIAL_LOOKUP, requestId: state.requestId + 1 };
      if (!flight) {
        return { ...cleared, inputError: INVALID_FLIGHT };
      }
      return { ...cleared, phase: 'loading', flight, date: action.date.trim() || null };
    }
    case 'retry': {
      if (state.phase === 'loading' || state.recording || !state.flight) return state;
      return { ...INITIAL_LOOKUP, phase: 'loading', flight: state.flight, date: state.date, requestId: state.requestId + 1 };
    }
    case 'resolved': {
      if (action.requestId !== state.requestId || state.phase !== 'loading') return state;
      const options = recordOptions(action.lookup, action.recorded ?? [], action.now ?? Date.now(), action.modelAirports);
      return { ...state, phase: 'success', lookup: action.lookup, error: undefined, selected: defaultSelection(options) };
    }
    case 'failed': {
      if (action.requestId !== state.requestId || state.phase !== 'loading') return state;
      return { ...state, phase: 'error', lookup: null, error: action.error, selected: null };
    }
    case 'select': {
      if (state.phase !== 'success' || state.recording) return state;
      return { ...state, selected: action.key, message: null };
    }
    case 'record-start': {
      if (state.phase !== 'success' || state.recording || !state.selected) return state;
      return { ...state, recording: true, message: null };
    }
    case 'record-done':
    case 'record-failed':
      if (!state.recording) return state;
      return { ...state, recording: false, message: action.message };
    default:
      return state;
  }
}

// ── Choosing the exact flight instance ──────────────────────────────────────

/** Identifies one flight instance of a lookup: service date and departure airport (the flight number is shared). */
export function recordKey(record: Pick<FlightStatusRecord, 'flight_date' | 'departure_iata'>): string {
  return `${record.flight_date}|${record.departure_iata}`;
}

export interface RecordOption {
  key: string;
  record: FlightStatusRecord;
  /** A prediction may be recorded for it now. */
  recordable: boolean;
  /** Why it cannot be recorded (when not recordable). */
  reason?: string;
  /** The prediction already recorded for this flight instance, if any. */
  existing?: Evaluation;
}

/**
 * Each returned record, whether a prediction can be recorded for it, and why not.
 *
 * @param modelAirports airports the deployed model can encode; when unknown (not loaded) the backend still refuses
 */
export function recordOptions(lookup: FlightStatusLookup, recorded: Evaluation[], now: number = Date.now(),
  modelAirports?: readonly string[]): RecordOption[] {
  return lookup.records.map((record) => {
    const key = recordKey(record);
    const existing = recorded.find((e) => e.flight_iata === lookup.flight_iata && e.flight_date === record.flight_date
      && e.departure_iata === record.departure_iata);
    let reason: string | undefined;
    if (existing) {
      reason = 'Prediction already recorded';
    } else if (record.flight_status !== 'scheduled' || record.actual_departure) {
      reason = `Not before departure (status: ${record.flight_status ?? 'not reported'})`;
    } else if (!record.scheduled_departure) {
      reason = 'No scheduled departure reported';
    } else if (new Date(record.scheduled_departure).getTime() <= now) {
      reason = 'Scheduled departure has passed';
    } else if (!record.arrival_iata) {
      reason = 'No arrival airport reported';
    } else if (modelAirports && modelAirports.length > 0) {
      const unknown = [record.departure_iata, record.arrival_iata].filter((a) => !modelAirports.includes(a));
      if (unknown.length > 0) reason = `The delay model has no encoding for ${unknown.join(' and ')}`;
    }
    return { key, record, recordable: reason === undefined, reason, existing };
  });
}

/** Preselects the only recordable record; with several the user must choose. */
export function defaultSelection(options: RecordOption[]): string | null {
  const recordable = options.filter((o) => o.recordable);
  return recordable.length === 1 ? recordable[0].key : null;
}

/**
 * What a prediction is recorded for: the flight, date and departure airport of
 * the selected lookup record — never the form fields, which may have been
 * edited since the lookup. Null when nothing recordable is selected.
 */
export function predictionTarget(lookup: FlightStatusLookup | null, selected: string | null,
  recorded: Evaluation[] = [], now: number = Date.now(), modelAirports?: readonly string[]): PredictionTarget | null {
  if (!lookup || !selected) return null;
  const option = recordOptions(lookup, recorded, now, modelAirports).find((o) => o.key === selected);
  if (!option || !option.recordable) return null;
  return {
    flight_iata: lookup.flight_iata,
    flight_date: option.record.flight_date,
    departure_iata: option.record.departure_iata,
  };
}
