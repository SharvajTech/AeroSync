import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import type { Evaluation, EvaluationSummary, FlightStatusLookup } from '../api/evaluation';
import {
  actualDelayLabel,
  inputCategory,
  inputRows,
  normalizeFlightIata,
  outcomeTone,
  rate,
  reported,
  score,
  serviceError,
  serviceNotices,
  zonedLabel,
  zonedTime,
} from '../utils/evaluation';
import {
  INITIAL_LOOKUP,
  defaultSelection,
  lookupReducer,
  predictionTarget,
  recordKey,
  recordOptions,
  type LookupState,
} from '../utils/evaluationLookup';
import {
  FlightStatusView,
  InputsDetail,
  LookupResult,
  ModelScopeNote,
  PredictionsTable,
  ServiceNotices,
  SummaryView,
} from './EvaluationPage';

/** Two hours before AI101's scheduled departure (04:05 UTC). */
const NOW = Date.parse('2026-11-18T02:00:00Z');

function summary(overrides: Partial<EvaluationSummary> = {}): EvaluationSummary {
  return {
    predictions: 3,
    labelled: 2,
    pending: 1,
    cancelled: 0,
    unavailable: 0,
    missing_labels: 0,
    sufficient: false,
    min_labels_for_metrics: 30,
    min_per_class_for_auc: 5,
    confusion: { true_positive: 1, false_positive: 0, true_negative: 1, false_negative: 0 },
    accuracy: null,
    precision: null,
    recall: null,
    f1: null,
    roc_auc: null,
    brier_score: null,
    base_rate: null,
    mean_predicted_probability: null,
    with_imputed_inputs: 2,
    delay_threshold_minutes: 15,
    decision_threshold: 0.5,
    regression_metrics: 'Not applicable: the model predicts a probability of delay, not minutes',
    model_versions: ['stacking_ensemble@0123456789abcdef'],
    inputs: 'ALL',
    groups: [
      { inputs: 'ALL', predictions: 3, labelled: 2, delayed: 1, on_time: 1, pending: 1, missing_labels: 0, sufficient: false },
      { inputs: 'OBSERVED_ONLY', predictions: 0, labelled: 0, delayed: 0, on_time: 0, pending: 0, missing_labels: 0, sufficient: false },
      { inputs: 'WITH_IMPUTED', predictions: 3, labelled: 2, delayed: 1, on_time: 1, pending: 1, missing_labels: 0, sufficient: false },
    ],
    sample_requirement: 'Rates are reported from 30 labelled flights on. With fewer, each flight moves accuracy by more '
      + 'than 3 percentage points, so a handful of correct (or wrong) classifications says nothing about how reliable '
      + 'the model is. ROC-AUC also needs at least 5 delayed and 5 on-time flights.',
    notes: ['2 labelled flight(s); at least 30 are needed before rates are reported. Only counts are shown: these few '
      + 'outcomes, right or wrong, do not show whether the model is reliable.'],
    ...overrides,
  };
}

function evaluation(overrides: Partial<Evaluation> = {}): Evaluation {
  return {
    evaluation_id: 'e1',
    flight_iata: 'AI101',
    flight_date: '2026-11-18',
    departure_iata: 'BOM',
    arrival_iata: 'DEL',
    scheduled_departure: '2026-11-18T04:05:00Z',
    predicted_at: '2026-11-18T02:00:00Z',
    model_name: 'stacking_ensemble',
    model_version: 'stacking_ensemble@0123456789abcdef',
    delay_probability: 0.72,
    decision_threshold: 0.5,
    predicted_delayed: true,
    features: { departure_hour: 9 },
    feature_provenance: { departure_hour: 'SCHEDULE', crew_duty_hours: 'IMPUTED_TRAINING_MEDIAN', aircraft_type: 'IMPUTED_DEFAULT' },
    departure_timezone: 'Asia/Kolkata',
    imputed_feature_count: 2,
    schedule_source: 'AVIATIONSTACK',
    schedule_retrieved_at: '2026-11-18T02:00:00Z',
    outcome_status: 'PENDING',
    delay_threshold_minutes: 15,
    outcome_attempts: 0,
    created_by: 'bom.ops',
    ...overrides,
  };
}

const LOOKUP: FlightStatusLookup = {
  flight_iata: 'AI101',
  requested_date: '2026-11-18',
  data_source: 'AVIATIONSTACK',
  source: 'PROVIDER',
  retrieved_at: '2026-11-18T02:00:00Z',
  provider_callable: true,
  records: [{
    flight_date: '2026-11-18',
    departure_iata: 'BOM',
    arrival_iata: 'DEL',
    flight_status: 'scheduled',
    scheduled_departure: '2026-11-18T04:05:00Z',
    departure_timezone: 'Asia/Kolkata',
    first_retrieved_at: '2026-11-18T02:00:00Z',
    retrieved_at: '2026-11-18T02:00:00Z',
  }],
};

describe('evaluation summary', () => {
  it('shows counts but withholds every rate while labels are insufficient', () => {
    const html = renderToStaticMarkup(<SummaryView summary={summary()} />);
    expect(html).toContain('2 of 30 needed for rates');
    expect(html).toContain('says nothing about how reliable the model is');
    expect(html).toContain('counts, not evidence of reliability');
    expect(html).toContain('data-testid="confusion-matrix"');
    expect(html).not.toContain('100.0 %');
    expect((html.match(/Withheld/g) ?? []).length).toBe(7);
    expect(html).toContain('Not applicable');
    expect(html).toContain('at least 15 min');
  });

  it('shows rates once enough flights are labelled, and says when one is undefined', () => {
    const html = renderToStaticMarkup(<SummaryView summary={summary({
      sufficient: true, labelled: 40, accuracy: 0.65, base_rate: 0.3, precision: null, recall: 0.5, f1: null,
      roc_auc: 0.712, brier_score: 0.2104,
      notes: ['Precision is undefined: the model predicted no delay for any labelled flight'],
    })} />);
    expect(html).toContain('65.0 %');
    expect(html).toContain('30.0 %');
    expect(html).toContain('Undefined');
    expect(html).toContain('0.712');
    expect(html).toContain('0.210');
    expect(html).toContain('Precision is undefined');
    expect(html).not.toContain('Withheld');
  });
});

describe('flight status view', () => {
  it('shows times at the departure airport and never fills unreported fields', () => {
    const html = renderToStaticMarkup(<FlightStatusView lookup={LOOKUP} canOperate onRecord={() => {}} now={NOW}
      selected="2026-11-18|BOM" />);
    expect(html).toContain('Fetched from Aviationstack');
    expect(html).toContain('18 Nov 09:35');
    expect(html).toContain('GMT+5:30');
    expect(html).toContain('Not reported');
    expect(html).toContain('data-testid="record-prediction"');
    expect(html).toContain('Record pre-departure prediction for AI101 on 2026-11-18 from BOM');
  });

  it('offers no recording to viewers and none for a flight that is not scheduled', () => {
    const viewer = renderToStaticMarkup(<FlightStatusView lookup={{ ...LOOKUP, provider_callable: false, source: 'CACHE' }}
      canOperate={false} onRecord={() => {}} now={NOW} />);
    expect(viewer).not.toContain('record-prediction');
    expect(viewer).toContain('viewers see stored status only');
    const departed = renderToStaticMarkup(<FlightStatusView
      lookup={{ ...LOOKUP, records: [{ ...LOOKUP.records[0], flight_status: 'active', actual_departure: '2026-11-18T04:20:00Z' }] }}
      canOperate
      onRecord={() => {}}
      now={NOW}
    />);
    expect(departed).not.toContain('record-prediction');
    expect(departed).toContain('18 Nov 09:50');
    expect(departed).toContain('Not before departure (status: active)');
  });
});

describe('predictions table', () => {
  it('lists predictions with their imputed inputs and outcome', () => {
    const html = renderToStaticMarkup(<PredictionsTable predictions={[
      evaluation(),
      evaluation({ evaluation_id: 'e2', outcome_status: 'LABELLED', actual_delay_minutes: 27, actual_delayed: true }),
    ]} />);
    expect(html).toContain('72 %');
    expect(html).toContain('2 imputed');
    expect(html).toContain('aria-expanded="false"');
    expect(html).toContain('Waiting for outcome');
    expect(html).toContain('27 min late (delayed, ≥ 15 min)');
  });

  it('says so when there is nothing yet', () => {
    expect(renderToStaticMarkup(<PredictionsTable predictions={[]} />)).toContain('No predictions recorded yet');
  });
});

describe('scope note', () => {
  it('does not claim the Streamlit-only model features for this app', () => {
    const html = renderToStaticMarkup(<ModelScopeNote />);
    expect(html).toContain('part of the Streamlit dashboard, not of this web app');
    expect(html).toContain('synthetic dataset');
  });
});

describe('evaluation helpers', () => {
  it('formats or withholds metrics', () => {
    expect(rate(0.5, { sufficient: false })).toBe('Withheld');
    expect(rate(null, { sufficient: true })).toBe('Undefined');
    expect(rate(0.123, { sufficient: true })).toBe('12.3 %');
    expect(score(null, { sufficient: true })).toBe('Not computed');
  });

  it('labels outcomes without inventing them', () => {
    expect(actualDelayLabel(evaluation())).toBe('—');
    expect(actualDelayLabel(evaluation({ outcome_status: 'LABELLED', actual_delay_minutes: -3, actual_delayed: false })))
      .toBe('3 min early (on time)');
    expect(outcomeTone(evaluation({ outcome_status: 'LABELLED', actual_delayed: false }))).toBe('danger');
    expect(outcomeTone(evaluation({ outcome_status: 'LABELLED', actual_delayed: true }))).toBe('success');
    expect(reported(undefined)).toBe('Not reported');
    expect(reported(0, (m) => `${m} min`)).toBe('0 min');
  });

  it('accepts IATA flight numbers only', () => {
    expect(normalizeFlightIata(' ai 101 ')).toBe('AI101');
    expect(normalizeFlightIata('6E2134')).toBe('6E2134');
    expect(normalizeFlightIata('../x')).toBeNull();
    expect(normalizeFlightIata('AI10101')).toBeNull();
  });
});

// ── Corrections: stale lookup, exact record, time zones, provenance, outages ──

function lookupOf(records: FlightStatusLookup['records'], flight = 'AI101'): FlightStatusLookup {
  return { ...LOOKUP, flight_iata: flight, records };
}

const AI101_TODAY = LOOKUP.records[0];
const AI101_TOMORROW = {
  ...AI101_TODAY,
  flight_date: '2026-11-19',
  scheduled_departure: '2026-11-19T04:05:00Z',
};

function render(state: LookupState, recorded: Evaluation[] = []): string {
  return renderToStaticMarkup(<LookupResult state={state} canOperate recorded={recorded} onRecord={() => {}}
    onRetry={() => {}} now={NOW} />);
}

describe('flight lookup: a result never outlives its request', () => {
  it('AI101, then "not a flight", then Look up again: the AI101 result is gone and stays gone', () => {
    // 1. AI101 is looked up and shown.
    let state = lookupReducer(INITIAL_LOOKUP, { type: 'submit', flight: 'AI101', date: '' });
    expect(state.phase).toBe('loading');
    state = lookupReducer(state, { type: 'resolved', requestId: state.requestId, lookup: LOOKUP, now: NOW });
    expect(render(state)).toContain('data-testid="flight-status"');

    // 2. The flight field is changed to an invalid entry and submitted.
    state = lookupReducer(state, { type: 'submit', flight: 'not a flight', date: '' });
    let html = render(state);
    expect(state.lookup).toBeNull();
    expect(state.selected).toBeNull();
    expect(html).toContain('Enter an IATA flight number such as AI101');
    expect(html).not.toContain('data-testid="flight-status"');
    expect(html).not.toContain('AI101 on 2026-11-18');
    expect(html).not.toContain('record-prediction');

    // 3. "Look up" pressed again with the same invalid entry: still nothing from AI101.
    state = lookupReducer(state, { type: 'submit', flight: 'not a flight', date: '' });
    html = render(state);
    expect(html).toContain('data-phase="invalid"');
    expect(html).not.toContain('data-testid="flight-status"');
    expect(html).not.toContain('BOM →');
  });

  it('a new submit clears the previous result, error and message before the answer arrives', () => {
    let state = lookupReducer(INITIAL_LOOKUP, { type: 'submit', flight: 'AI101', date: '' });
    state = lookupReducer(state, { type: 'resolved', requestId: state.requestId, lookup: LOOKUP, now: NOW });
    state = lookupReducer(state, { type: 'record-start' });
    state = lookupReducer(state, { type: 'record-done', message: { tone: 'success', title: 'Recorded AI101', detail: '' } });
    expect(render(state)).toContain('Recorded AI101');

    state = lookupReducer(state, { type: 'submit', flight: 'AI102', date: '' });
    const html = render(state);
    expect(state).toMatchObject({ phase: 'loading', lookup: null, message: null, selected: null, error: undefined });
    expect(html).toContain('Looking up AI102');
    expect(html).not.toContain('Recorded AI101');
    expect(html).not.toContain('data-testid="flight-status"');

    state = lookupReducer(state, { type: 'failed', requestId: state.requestId, error: { kind: 'network', message: 'offline' } });
    const failed = render(state);
    expect(failed).toContain('data-testid="lookup-error"');
    expect(failed).not.toContain('data-testid="flight-status"');
    expect(failed).toContain('Retry');
  });

  it('ignores a second submit while a lookup runs and answers for an older request', () => {
    const first = lookupReducer(INITIAL_LOOKUP, { type: 'submit', flight: 'AI101', date: '' });
    const again = lookupReducer(first, { type: 'submit', flight: 'AI101', date: '' });
    expect(again).toBe(first);
    const failed = lookupReducer(first, { type: 'failed', requestId: first.requestId, error: new Error('down') });
    const retried = lookupReducer(failed, { type: 'retry' });
    expect(retried.requestId).toBe(first.requestId + 1);
    const late = lookupReducer(retried, { type: 'resolved', requestId: first.requestId, lookup: LOOKUP, now: NOW });
    expect(late).toBe(retried);
    expect(late.lookup).toBeNull();
  });

  it('shows an empty state before the first lookup and a loading state during one', () => {
    expect(render(INITIAL_LOOKUP)).toContain('data-testid="lookup-empty"');
    const loading = lookupReducer(INITIAL_LOOKUP, { type: 'submit', flight: 'ai 101', date: '' });
    expect(render(loading)).toContain('Looking up AI101');
  });
});

describe('recording the exact flight instance', () => {
  it('several returned flights: nothing is preselected and the chosen record is what is recorded', () => {
    const lookup = lookupOf([AI101_TODAY, AI101_TOMORROW]);
    let state = lookupReducer(INITIAL_LOOKUP, { type: 'submit', flight: 'AI101', date: '' });
    state = lookupReducer(state, { type: 'resolved', requestId: state.requestId, lookup, now: NOW });
    expect(state.selected).toBeNull();
    expect(predictionTarget(state.lookup, state.selected, [], NOW)).toBeNull();
    let html = render(state);
    expect(html).toContain('2 departures can be predicted: choose the exact date and departure airport');
    expect(html).toMatch(/data-testid="record-prediction"[^>]*disabled=""|disabled=""[^>]*data-testid="record-prediction"/);
    expect(lookupReducer(state, { type: 'record-start' })).toBe(state);

    state = lookupReducer(state, { type: 'select', key: recordKey(AI101_TOMORROW) });
    expect(predictionTarget(state.lookup, state.selected, [], NOW))
      .toEqual({ flight_iata: 'AI101', flight_date: '2026-11-19', departure_iata: 'BOM' });
    html = render(state);
    expect(html).toContain('Record pre-departure prediction for AI101 on 2026-11-19 from BOM');
  });

  it('uses the date of the looked-up record, not a date typed into the form afterwards', () => {
    let state = lookupReducer(INITIAL_LOOKUP, { type: 'submit', flight: 'AI101', date: '2026-11-18' });
    state = lookupReducer(state, { type: 'resolved', requestId: state.requestId, lookup: lookupOf([AI101_TODAY]), now: NOW });
    // The form's date field now says 2026-11-25; the reducer and the target never read it.
    const target = predictionTarget(state.lookup, state.selected, [], NOW);
    expect(target).toEqual({ flight_iata: 'AI101', flight_date: '2026-11-18', departure_iata: 'BOM' });
  });

  it('a multi-leg flight is told apart by its departure airport', () => {
    const second = { ...AI101_TODAY, departure_iata: 'DEL', arrival_iata: 'BLR', scheduled_departure: '2026-11-18T07:40:00Z' };
    const options = recordOptions(lookupOf([AI101_TODAY, second]), [], NOW);
    expect(options.map((o) => o.key)).toEqual(['2026-11-18|BOM', '2026-11-18|DEL']);
    expect(defaultSelection(options)).toBeNull();
    expect(predictionTarget(lookupOf([AI101_TODAY, second]), '2026-11-18|DEL', [], NOW)?.departure_iata).toBe('DEL');
  });

  it('a flight instance already recorded cannot be recorded again', () => {
    const recorded = [evaluation({ flight_date: '2026-11-18', departure_iata: 'BOM' })];
    const options = recordOptions(lookupOf([AI101_TODAY, AI101_TOMORROW]), recorded, NOW);
    expect(options[0]).toMatchObject({ recordable: false, reason: 'Prediction already recorded' });
    expect(options[1].recordable).toBe(true);
    expect(defaultSelection(options)).toBe('2026-11-19|BOM');
    expect(predictionTarget(lookupOf([AI101_TODAY]), '2026-11-18|BOM', recorded, NOW)).toBeNull();
    const html = renderToStaticMarkup(<FlightStatusView lookup={lookupOf([AI101_TODAY])} canOperate recorded={recorded}
      onRecord={() => {}} now={NOW} />);
    expect(html).toContain('Prediction already recorded');
    expect(html).not.toContain('data-testid="record-prediction"');
  });

  it('a flight the model cannot encode is not offered for recording', () => {
    const london = { ...AI101_TODAY, departure_iata: 'LHR', departure_timezone: 'Europe/London' };
    const airports = ['AMD', 'BLR', 'BOM', 'CCU', 'DEL', 'GOI', 'HYD', 'MAA', 'PNQ'];
    const options = recordOptions(lookupOf([london], 'BA138'), [], NOW, airports);
    expect(options[0]).toMatchObject({ recordable: false, reason: 'The delay model has no encoding for LHR' });
    expect(predictionTarget(lookupOf([london], 'BA138'), recordKey(london), [], NOW, airports)).toBeNull();
    expect(recordOptions(lookupOf([AI101_TODAY]), [], NOW, airports)[0].recordable).toBe(true);
  });

  it('a departure time that has passed is not recordable', () => {
    const options = recordOptions(lookupOf([AI101_TODAY]), [], Date.parse('2026-11-18T04:06:00Z'));
    expect(options[0]).toMatchObject({ recordable: false, reason: 'Scheduled departure has passed' });
  });

  it('a second record attempt while one runs is ignored', () => {
    let state = lookupReducer(INITIAL_LOOKUP, { type: 'submit', flight: 'AI101', date: '' });
    state = lookupReducer(state, { type: 'resolved', requestId: state.requestId, lookup: LOOKUP, now: NOW });
    const recording = lookupReducer(state, { type: 'record-start' });
    expect(recording.recording).toBe(true);
    expect(lookupReducer(recording, { type: 'record-start' })).toBe(recording);
    expect(lookupReducer(recording, { type: 'submit', flight: 'AI102', date: '' })).toBe(recording);
    expect(render(recording)).toContain('Recording…');
  });
});

describe('time zones: departure-airport time, labelled, never assumed', () => {
  it('converts to each airport zone, including summer time', () => {
    expect(zonedTime('2026-11-18T08:20:00Z', 'Europe/London')).toMatchObject({ text: '18 Nov 08:20', zoneLabel: 'GMT', local: true });
    expect(zonedTime('2026-07-10T08:20:00Z', 'Europe/London')).toMatchObject({ text: '10 Jul 09:20', zoneLabel: 'BST' });
    expect(zonedTime('2026-11-18T13:20:00Z', 'America/New_York')).toMatchObject({ text: '18 Nov 08:20', zoneLabel: 'GMT-5' });
    expect(zonedTime('2026-07-10T23:00:00Z', 'America/New_York')).toMatchObject({ text: '10 Jul 19:00', zoneLabel: 'GMT-4' });
    expect(zonedTime('2026-11-18T04:05:00Z', 'Asia/Kolkata')).toMatchObject({ text: '18 Nov 09:35', zoneLabel: 'GMT+5:30' });
  });

  it('shows UTC, labelled, when the airport zone is unknown (no default zone)', () => {
    expect(zonedTime('2026-11-18T04:05:00Z', undefined)).toMatchObject({ text: '18 Nov 04:05', zoneLabel: 'UTC', local: false });
    expect(zonedTime('2026-11-18T04:05:00Z', 'Mars/Olympus')?.zoneLabel).toBe('UTC');
    expect(zonedLabel('2026-11-18T04:05:00Z', null)).toBe('18 Nov 04:05 UTC (airport time zone unknown)');
    expect(zonedLabel(undefined, 'Europe/London')).toBe('Not reported');
  });

  it('the predictions table shows scheduled, recorded and actual times in each departure zone', () => {
    const london = evaluation({
      evaluation_id: 'lhr', flight_iata: 'BA117', departure_iata: 'LHR', arrival_iata: 'JFK',
      departure_timezone: 'Europe/London', scheduled_departure: '2026-11-18T08:20:00Z', predicted_at: '2026-11-18T06:05:00Z',
      outcome_status: 'LABELLED', actual_departure: '2026-11-18T08:41:00Z', actual_delay_minutes: 21, actual_delayed: true,
    });
    const newYork = evaluation({
      evaluation_id: 'jfk', flight_iata: 'BA178', departure_iata: 'JFK', arrival_iata: 'LHR',
      departure_timezone: 'America/New_York', scheduled_departure: '2026-07-10T23:00:00Z', predicted_at: '2026-07-10T20:30:00Z',
    });
    const unknown = evaluation({ evaluation_id: 'old', departure_timezone: undefined });
    const html = renderToStaticMarkup(<PredictionsTable predictions={[london, newYork, unknown]} />);
    expect(html).toContain('<th>Prediction recorded</th>');
    expect(html).not.toContain('<th>Predicted</th>');
    expect(html).toContain('<th>Probability</th>');
    expect(html).toContain('18 Nov 08:20 <span class="details__muted">GMT</span>');
    expect(html).toContain('18 Nov 06:05 <span class="details__muted">GMT</span>');
    expect(html).toContain('2 h 15 min before departure');
    expect(html).toContain('18 Nov 08:41 <span class="details__muted">GMT</span>');
    expect(html).toContain('10 Jul 19:00 <span class="details__muted">GMT-4</span>');
    expect(html).toContain('10 Jul 16:30 <span class="details__muted">GMT-4</span>');
    expect(html).toContain('America/New_York');
    expect(html).toContain('18 Nov 04:05 <span class="details__muted">UTC</span>');
    expect(html).toContain('airport time zone unknown');
    expect(html).toContain('title="2026-11-18T08:20:00Z (stored in UTC)"');
  });
});

describe('model inputs: value, source, category and the exact reason', () => {
  const full = evaluation({
    features: {
      departure_hour: 9, route_distance_km: 1136, weather_score: 0, crew_duty_hours: 7.5, historical_delay_rate: 0.3,
      aircraft_age: 11, gate_turnaround_mins: 54, aircraft_type: 'A320',
    },
    feature_provenance: {
      departure_hour: 'SCHEDULE', route_distance_km: 'REFERENCE_DATA', weather_score: 'IMPUTED_TRAINING_MEDIAN',
      crew_duty_hours: 'IMPUTED_TRAINING_MEDIAN', historical_delay_rate: 'IMPUTED_TRAINING_MEDIAN',
      aircraft_age: 'IMPUTED_TRAINING_MEDIAN', gate_turnaround_mins: 'IMPUTED_TRAINING_MEDIAN', aircraft_type: 'IMPUTED_DEFAULT',
    },
    feature_notes: {
      departure_hour: 'Scheduled departure 2026-11-18T09:35 in Asia/Kolkata, from the provider\'s departure time zone',
      route_distance_km: 'Great-circle distance between the reference coordinates of BOM and DEL',
      weather_score: 'No weather observation at BOM was available at prediction time; training median 0 used',
      crew_duty_hours: 'No real crew data: AeroSync has no crew roster or duty-time source for real flights; training median 7.5 h used',
      historical_delay_rate: 'No real route-history source: past delays of this route are not available; training median 0.3 used',
      aircraft_age: 'Aircraft age unavailable: no source links the registration to a build year; training median 11 years used',
      gate_turnaround_mins: 'Gate turnaround unavailable: no real gate or inbound-turnaround data; training median 54 min used',
      aircraft_type: 'The provider reported no aircraft type; fallback A320 used',
    },
  });

  it('lists every input with its stored reason', () => {
    const rows = inputRows(full);
    expect(rows).toHaveLength(8);
    expect(rows.find((r) => r.feature === 'crew_duty_hours')).toMatchObject({
      value: '7.5', source: 'Imputed (training median)', category: 'Imputed',
    });
    expect(rows.find((r) => r.feature === 'crew_duty_hours')?.reason).toContain('No real crew data');
    expect(rows.find((r) => r.feature === 'historical_delay_rate')?.reason).toContain('No real route-history source');
    expect(rows.find((r) => r.feature === 'aircraft_age')?.reason).toContain('Aircraft age unavailable');
    expect(rows.find((r) => r.feature === 'gate_turnaround_mins')?.reason).toContain('Gate turnaround unavailable');
    expect(rows.find((r) => r.feature === 'weather_score')?.reason).toContain('training median 0 used');
    expect(rows.find((r) => r.feature === 'aircraft_type')).toMatchObject({ value: 'A320', category: 'Imputed' });
    expect(rows.find((r) => r.feature === 'departure_hour')).toMatchObject({ category: 'Provider-sourced', source: 'Schedule' });
    expect(rows.find((r) => r.feature === 'route_distance_km')).toMatchObject({ category: 'Reference data', value: '1136' });
  });

  it('categorizes every provenance tag', () => {
    expect(inputCategory('OBSERVED_WEATHER')).toBe('Observed');
    expect(inputCategory('ML_SERVICE_LIVE_WEATHER')).toBe('Observed');
    expect(inputCategory('PROVIDER')).toBe('Provider-sourced');
    expect(inputCategory('SCHEDULE')).toBe('Provider-sourced');
    expect(inputCategory('REFERENCE_DATA')).toBe('Reference data');
    expect(inputCategory('IMPUTED_DEFAULT')).toBe('Imputed');
  });

  it('older predictions without stored reasons say so instead of inventing one', () => {
    const rows = inputRows(evaluation());
    expect(rows.find((r) => r.feature === 'crew_duty_hours')?.reason)
      .toBe('No real crew data; training median used (general reason: recorded before reasons were stored)');
    expect(rows.find((r) => r.feature === 'departure_hour')?.reason).toBe('Not stored for this prediction');
    expect(rows.find((r) => r.feature === 'crew_duty_hours')?.value).toBe('Not recorded');
  });

  it('the expandable row renders the details table', () => {
    const html = renderToStaticMarkup(<PredictionsTable predictions={[full]} initiallyExpanded={['e1']} />);
    expect(html).toContain('aria-expanded="true"');
    expect(html).toContain('data-testid="inputs-e1"');
    expect(html).toContain('<th>Why this value</th>');
    expect(html).toContain('data-category="Imputed"');
    expect(html).toContain('No real route-history source');
    const detail = renderToStaticMarkup(<InputsDetail evaluation={full} />);
    expect((detail.match(/data-category="Imputed"/g) ?? []).length).toBe(6);
  });
});

describe('service outages', () => {
  it('names the ML service and Aviationstack separately', () => {
    expect(serviceError({ status: 503, code: 'model_unavailable', kind: 'http', message: 'The model service did not answer' }))
      .toMatchObject({ service: 'ml', retryable: true, title: 'Prediction service (ML) unavailable — nothing was recorded' });
    expect(serviceError({ status: 503, code: 'provider_unavailable', kind: 'http', message: 'timeout' }))
      .toMatchObject({ service: 'provider', retryable: true });
    expect(serviceError({ status: 503, code: 'provider_budget_exhausted', kind: 'http', message: 'used' }))
      .toMatchObject({ service: 'provider', retryable: false, title: 'Aviationstack monthly budget used' });
    expect(serviceError({ status: 409, code: 'already_recorded', kind: 'conflict', message: 'x' }).title).toBe('Already recorded');
    expect(serviceError({ status: null, kind: 'network', message: 'offline' })).toMatchObject({ service: 'backend', retryable: true });
  });

  it('builds notices from the system status, one per failing service', () => {
    const notices = serviceNotices({
      ml_service: { status: 'DOWN', detail: 'The ML service did not answer' },
      feeds: [{ feed: 'FLIGHT_STATUS', data_source: 'AVIATIONSTACK', status: 'RATE_LIMITED', last_error: 'Monthly request budget of 100 used' }],
    });
    expect(notices.map((n) => n.service)).toEqual(['ml', 'provider']);
    expect(notices[0].detail).toContain('recorded predictions and outcomes below are unaffected');
    expect(notices[1].title).toBe('Flight-status provider (Aviationstack) paused');
    expect(serviceNotices({ ml_service: { status: 'UP' }, feeds: [{ feed: 'FLIGHT_STATUS', data_source: 'AVIATIONSTACK', status: 'LIVE' }] }))
      .toEqual([]);
    const html = renderToStaticMarkup(<ServiceNotices notices={notices} onRetry={() => {}} />);
    expect(html).toContain('data-service="ml"');
    expect(html).toContain('data-service="provider"');
    expect(html).toContain('Check again');
  });

  it('a failed recording shows the failing service with a retry, and keeps the looked-up result', () => {
    let state = lookupReducer(INITIAL_LOOKUP, { type: 'submit', flight: 'AI101', date: '' });
    state = lookupReducer(state, { type: 'resolved', requestId: state.requestId, lookup: LOOKUP, now: NOW });
    state = lookupReducer(state, { type: 'record-start' });
    const failure = serviceError({ status: 503, code: 'model_unavailable', kind: 'http', message: 'The model service did not answer' });
    state = lookupReducer(state, { type: 'record-failed', message: { tone: 'error', ...failure } });
    const html = render(state);
    expect(html).toContain('Prediction service (ML) unavailable');
    expect(html).toContain('Retry');
    expect(html).toContain('data-testid="flight-status"');
    expect(state.recording).toBe(false);
  });
});
