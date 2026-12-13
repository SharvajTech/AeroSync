import { Fragment, useReducer, useRef, useState, type FormEvent } from 'react';
import { LuChevronDown, LuChevronRight, LuRefreshCw, LuSearch } from 'react-icons/lu';
import { apiCache } from '../api/endpoints';
import {
  evaluationApi,
  type Evaluation,
  type EvaluationSummary,
  type FlightStatusLookup,
  type InputsFilter,
  type ModelScope,
} from '../api/evaluation';
import { Card } from '../components/common/Card';
import { EmptyState, ErrorState, LoadingState } from '../components/common/States';
import { StatusBadge } from '../components/common/StatusBadge';
import { PageHeader } from '../components/layout/PageHeader';
import { useResource } from '../hooks/useResource';
import { useAirport } from '../state/AirportContext';
import { useSystemStatus } from '../state/SystemStatus';
import {
  INPUTS_FILTER_LABELS,
  actualDelayLabel,
  inputRows,
  isImputed,
  leadTime,
  outcomeLabel,
  outcomeTone,
  probability,
  rate,
  reported,
  score,
  serviceError,
  serviceNotices,
  zonedTime,
  type ServiceNotice,
} from '../utils/evaluation';
import {
  INITIAL_LOOKUP,
  lookupReducer,
  predictionTarget,
  recordOptions,
  type LookupMessage,
  type LookupState,
} from '../utils/evaluationLookup';

/** An instant in the departure airport's zone, with the zone named; UTC (labelled) when the zone is unknown. */
export function AirportTime({ instant, zone }: { instant: string | undefined; zone: string | undefined }) {
  const t = zonedTime(instant, zone);
  if (!t) return <>Not reported</>;
  return (
    <span title={`${instant} (stored in UTC)`}>
      {t.text} <span className="details__muted">{t.zoneLabel}</span>
      <span className="details__muted" style={{ display: 'block' }}>{t.local ? t.zone : 'airport time zone unknown'}</span>
    </span>
  );
}

const SUMMARY_KEY = 'evaluation:summary:';

/**
 * Real-world evaluation of the delay model: pre-departure predictions of real
 * flights (Aviationstack schedules) compared with their actual departures.
 * The model's interactive explanations stay in the Streamlit dashboard; this
 * page only shows what the backend recorded.
 */
export function EvaluationPage() {
  const { user } = useAirport();
  const status = useSystemStatus();
  const [inputs, setInputs] = useState<InputsFilter>('ALL');
  const summary = useResource<EvaluationSummary>(SUMMARY_KEY + inputs, () => evaluationApi.summary(null, inputs));
  const predictions = useResource<Evaluation[]>('evaluation:predictions', () => evaluationApi.predictions());
  const [notice, setNotice] = useState<LookupMessage | null>(null);
  const [busy, setBusy] = useState(false);
  const refresh = () => {
    apiCache.invalidate(SUMMARY_KEY);   // every input filter, not only the one shown
    summary.reload();
    predictions.reload();
  };

  const reconcile = async () => {
    if (busy) return;
    setBusy(true);
    setNotice(null);
    try {
      const result = await evaluationApi.reconcile();
      setNotice({
        tone: 'success',
        title: `${result.labelled} outcome(s) recorded, ${result.still_pending} still waiting`,
        detail: result.notes.join(' · '),
      });
      refresh();
    } catch (error) {
      const { title, detail, retryable } = serviceError(error);
      setNotice({ tone: 'error', title, detail, retryable });
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHeader
        title="Model evaluation"
        subtitle="Pre-departure delay predictions of real flights compared with what actually happened"
      />
      <ModelScopeNote />
      <ServiceNotices notices={serviceNotices(status.data)} onRetry={status.refresh} />
      <div className="settings-grid">
        <FlightStatusCard canOperate={user.can_operate} recorded={predictions.data ?? []} onRecorded={refresh} />
        <Card
          title="Real-world metrics"
          actions={(
            <>
              {user.can_operate && (
                <button type="button" className="button button--outline button--small" onClick={reconcile} disabled={busy}>
                  {busy ? 'Fetching…' : 'Fetch outcomes now'}
                </button>
              )}
              <button type="button" className="button button--ghost button--small" onClick={refresh} aria-label="Refresh evaluation">
                <LuRefreshCw aria-hidden />
              </button>
            </>
          )}
        >
          {notice && <MessageView message={notice} onRetry={notice.retryable ? reconcile : undefined} testId="evaluation-notice" />}
          <label className="field">
            <span className="field__label">Predictions included</span>
            <select className="select select--small" value={inputs} onChange={(e) => setInputs(e.target.value as InputsFilter)}
              aria-label="Predictions included in the metrics">
              {(Object.keys(INPUTS_FILTER_LABELS) as InputsFilter[]).map((key) => (
                <option key={key} value={key}>{INPUTS_FILTER_LABELS[key]}</option>
              ))}
            </select>
          </label>
          {summary.loading && <LoadingState label="Loading metrics…" />}
          {summary.error !== undefined && <ErrorState error={summary.error} onRetry={summary.reload} />}
          {summary.data && <SummaryView summary={summary.data} />}
        </Card>
      </div>
      <Card title="Recorded predictions">
        {predictions.loading && !predictions.data && <LoadingState label="Loading predictions…" />}
        {predictions.error !== undefined && <ErrorState error={predictions.error} onRetry={predictions.reload} />}
        {predictions.data && <PredictionsTable predictions={predictions.data} />}
      </Card>
    </>
  );
}

/** What this page is and is not, so nothing is mistaken for a capability of the React dashboard. */
export function ModelScopeNote() {
  return (
    <p className="details__muted" data-testid="model-scope-note">
      The delay model was trained on AeroSync&apos;s synthetic dataset; this page measures it on real flights. Interactive
      delay predictions, SHAP explanations, GNN cascade risk and RAG evidence are part of the Streamlit dashboard, not of
      this web app. Inputs AeroSync has no real source for (crew duty hours, aircraft age, route delay history, gate
      turnaround) are filled with the training medians and flagged on every prediction.
    </p>
  );
}

/** Outages of the ML service or of Aviationstack, named separately; recorded data is not affected. */
export function ServiceNotices({ notices, onRetry }: { notices: ServiceNotice[]; onRetry?: () => void }) {
  if (notices.length === 0) return null;
  return (
    <div data-testid="service-notices">
      {notices.map((n) => (
        <p key={n.service} className="notice notice--warning" role="status" data-service={n.service}>
          <strong>{n.title}.</strong> {n.detail}
          {onRetry && (
            <>
              {' '}
              <button type="button" className="button button--ghost button--small" onClick={onRetry}>Check again</button>
            </>
          )}
        </p>
      ))}
    </div>
  );
}

/** A success or failure message; failures that may pass get a retry button. */
export function MessageView({ message, onRetry, testId }: { message: LookupMessage; onRetry?: () => void; testId?: string }) {
  return (
    <div className={`notice ${message.tone === 'success' ? 'notice--success' : 'notice--danger'}`}
      role={message.tone === 'error' ? 'alert' : 'status'} data-testid={testId}>
      <strong>{message.title}</strong>
      {message.detail && <> — {message.detail}</>}
      {onRetry && (
        <>
          {' '}
          <button type="button" className="button button--secondary button--small" onClick={onRetry}>
            <LuRefreshCw aria-hidden /> Retry
          </button>
        </>
      )}
    </div>
  );
}

function FlightStatusCard({ canOperate, recorded, onRecorded }: {
  canOperate: boolean;
  recorded: Evaluation[];
  onRecorded: () => void;
}) {
  const [flight, setFlight] = useState('');
  const [date, setDate] = useState('');
  const [state, dispatch] = useReducer(lookupReducer, INITIAL_LOOKUP);
  const scope = useResource<ModelScope>('evaluation:model-scope', () => evaluationApi.modelScope());
  const modelAirports = scope.data?.model_airports;
  const airportsRef = useRef(modelAirports);
  airportsRef.current = modelAirports;
  // The latest state, also between a dispatch and the next render, so a double click cannot start a second request.
  const current = useRef(state);
  current.current = state;
  const recordedRef = useRef(recorded);
  recordedRef.current = recorded;
  const phase = state.phase;

  /** Applies a submit or retry and, when it starts a lookup, sends exactly one request for it. */
  const start = (action: { type: 'submit'; flight: string; date: string } | { type: 'retry' }) => {
    const before = current.current;
    const next = lookupReducer(before, action);
    current.current = next;
    dispatch(action);
    if (next.phase !== 'loading' || next.requestId === before.requestId || !next.flight) return;
    const { requestId } = next;
    evaluationApi.flightStatus(next.flight, next.date).then(
      (lookup) => dispatch({ type: 'resolved', requestId, lookup, recorded: recordedRef.current,
        modelAirports: airportsRef.current }),
      (error: unknown) => dispatch({ type: 'failed', requestId, error }),
    );
  };

  const submit = (event: FormEvent) => {
    event.preventDefault();
    start({ type: 'submit', flight, date });
  };

  const record = async () => {
    const before = current.current;
    const target = predictionTarget(before.lookup, before.selected, recordedRef.current, Date.now(), airportsRef.current);
    if (!target || before.recording) return;
    current.current = lookupReducer(before, { type: 'record-start' });
    dispatch({ type: 'record-start' });
    try {
      const evaluation = await evaluationApi.predict(target);
      dispatch({
        type: 'record-done',
        message: {
          tone: 'success',
          title: `Recorded ${evaluation.flight_iata} on ${evaluation.flight_date} from ${evaluation.departure_iata}`,
          detail: `${probability(evaluation.delay_probability)} delay probability (${evaluation.imputed_feature_count} `
            + 'imputed input(s)); the outcome is fetched after the flight.',
        },
      });
      onRecorded();
    } catch (e) {
      const { title, detail, retryable } = serviceError(e);
      dispatch({ type: 'record-failed', message: { tone: 'error', title, detail, retryable } });
    }
  };

  return (
    <Card title="Flight status (Aviationstack)">
      <form className="report-form" onSubmit={submit} noValidate aria-label="Look up flight status">
        <label className="field">
          <span className="field__label">Flight</span>
          <input className="input" value={flight} onChange={(e) => setFlight(e.target.value)} placeholder="AI101" maxLength={10} />
        </label>
        <label className="field report-form__wide">
          <span className="field__label">Date (optional, departure-local)</span>
          <input className="input" type="date" value={date} onChange={(e) => setDate(e.target.value)} />
        </label>
        <div className="report-form__actions">
          <button type="submit" className="button button--primary button--small" disabled={phase === 'loading' || state.recording}
            aria-busy={phase === 'loading'}>
            <LuSearch aria-hidden /> {phase === 'loading' ? 'Looking up…' : 'Look up'}
          </button>
        </div>
      </form>
      <LookupResult state={state} canOperate={canOperate} recorded={recorded} modelAirports={modelAirports}
        onSelect={(key) => dispatch({ type: 'select', key })} onRecord={record} onRetry={() => start({ type: 'retry' })} />
    </Card>
  );
}

/**
 * Presentational: exactly one of empty, loading, error or result — derived
 * from the lookup state alone, so a previous result can never show next to a
 * new error, an invalid entry or a running request.
 */
export function LookupResult({ state, canOperate, recorded, modelAirports, onSelect, onRecord, onRetry, now }: {
  state: LookupState;
  canOperate: boolean;
  recorded: Evaluation[];
  modelAirports?: readonly string[];
  onSelect?: (key: string) => void;
  onRecord?: () => void;
  onRetry?: () => void;
  now?: number;
}) {
  let body;
  if (state.inputError) {
    body = <p className="field__error" role="alert" data-testid="lookup-input-error">{state.inputError}</p>;
  } else if (state.phase === 'loading') {
    body = <LoadingState label={`Looking up ${state.flight ?? ''}…`} />;
  } else if (state.phase === 'error') {
    const failure = serviceError(state.error);
    body = (
      <MessageView message={{ tone: 'error', title: failure.title, detail: failure.detail }}
        onRetry={failure.retryable ? onRetry : undefined} testId="lookup-error" />
    );
  } else if (state.phase === 'success' && state.lookup) {
    body = (
      <FlightStatusView lookup={state.lookup} canOperate={canOperate} recorded={recorded} modelAirports={modelAirports}
        selected={state.selected}
        recording={state.recording} onSelect={onSelect} onRecord={onRecord} now={now} />
    );
  } else {
    body = <p className="details__muted" data-testid="lookup-empty">Enter a flight number to see what Aviationstack reports.</p>;
  }
  return (
    <div data-testid="lookup-result" data-phase={state.inputError ? 'invalid' : state.phase}>
      {body}
      {state.message && (
        <MessageView message={state.message} onRetry={state.message.retryable ? onRecord : undefined} testId="record-message" />
      )}
    </div>
  );
}

/** Presentational: what the provider reported, with its source and retrieval time, and the record choice. */
export function FlightStatusView({
  lookup, canOperate, recorded = [], modelAirports, selected = null, recording = false, onSelect, onRecord, now,
}: {
  lookup: FlightStatusLookup;
  canOperate: boolean;
  recorded?: Evaluation[];
  modelAirports?: readonly string[];
  selected?: string | null;
  recording?: boolean;
  onSelect?: (key: string) => void;
  onRecord?: () => void;
  now?: number;
}) {
  const options = recordOptions(lookup, recorded, now, modelAirports);
  const recordable = options.filter((o) => o.recordable);
  const choosing = canOperate && onRecord !== undefined;
  const target = predictionTarget(lookup, selected, recorded, now, modelAirports);
  return (
    <div data-testid="flight-status">
      <p className="details__muted">
        {lookup.source === 'PROVIDER' ? 'Fetched from Aviationstack' : 'Stored Aviationstack status'}
        {lookup.retrieved_at ? ` · retrieved ${new Date(lookup.retrieved_at).toISOString().slice(0, 16).replace('T', ' ')} UTC` : ''}
        {!lookup.provider_callable ? ' · viewers see stored status only' : ''}
      </p>
      {(lookup.notes ?? []).map((note) => <p key={note} className="details__muted">{note}</p>)}
      {options.length === 0 ? (
        <EmptyState title={`No status for ${lookup.flight_iata}`} />
      ) : (
        <div className="table-wrap">
          <table className="table table--compact">
            <thead>
              <tr>
                {choosing && <th><span className="visually-hidden">Choose</span></th>}
                <th>Date</th><th>Route</th><th>Status</th><th>Scheduled departure</th><th>Estimated</th>
                <th>Actual departure</th><th>Delay</th>
              </tr>
            </thead>
            <tbody>
              {options.map(({ key, record: r, recordable: canRecord, reason }) => (
                <tr key={key} data-record={key}>
                  {choosing && (
                    <td>
                      <input type="radio" name={`record-${lookup.flight_iata}`} value={key} checked={selected === key}
                        disabled={!canRecord || recording} onChange={() => onSelect?.(key)}
                        aria-label={`${lookup.flight_iata} ${r.flight_date} from ${r.departure_iata}`} title={reason} />
                    </td>
                  )}
                  <td>{r.flight_date}</td>
                  <td className="table__strong">{r.departure_iata} → {reported(r.arrival_iata)}</td>
                  <td>
                    {reported(r.flight_status)}
                    {choosing && reason && <div className="details__muted">{reason}</div>}
                  </td>
                  <td><AirportTime instant={r.scheduled_departure} zone={r.departure_timezone} /></td>
                  <td><AirportTime instant={r.estimated_departure} zone={r.departure_timezone} /></td>
                  <td><AirportTime instant={r.actual_departure} zone={r.departure_timezone} /></td>
                  <td>{reported(r.departure_delay_minutes, (m) => `${m} min`)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {lookup.records.some((r) => r.warnings) && (
        <p className="details__muted">Provider data issues: {lookup.records.map((r) => r.warnings).filter(Boolean).join('; ')}</p>
      )}
      {choosing && recordable.length > 1 && !target && (
        <p className="details__muted" data-testid="choose-record">
          {recordable.length} departures can be predicted: choose the exact date and departure airport.
        </p>
      )}
      {choosing && recordable.length > 0 && (
        <button type="button" className="button button--outline button--small" onClick={onRecord}
          disabled={!target || recording} data-testid="record-prediction">
          {recording ? 'Recording…' : target
            ? `Record pre-departure prediction for ${target.flight_iata} on ${target.flight_date} from ${target.departure_iata}`
            : 'Record pre-departure prediction'}
        </button>
      )}
    </div>
  );
}

/** Presentational: counts always; rates only when enough flights have an actual outcome. */
export function SummaryView({ summary }: { summary: EvaluationSummary }) {
  const c = summary.confusion;
  const groups = summary.groups ?? [];
  return (
    <div data-testid="evaluation-summary">
      <p className="details__muted" data-testid="sample-requirement">{summary.sample_requirement}</p>
      <h3 className="details__label">Sample</h3>
      <dl className="kv kv--wide">
        <dt>Predictions{summary.inputs !== 'ALL' ? ` (${INPUTS_FILTER_LABELS[summary.inputs].toLowerCase()})` : ''}</dt>
        <dd>{summary.predictions} ({summary.pending} waiting for their outcome)</dd>
        <dt>With an actual outcome</dt>
        <dd>
          {summary.labelled}
          {' '}
          {summary.sufficient ? (
            <StatusBadge tone="success">Enough for rates</StatusBadge>
          ) : (
            <StatusBadge tone="warning">{summary.labelled} of {summary.min_labels_for_metrics} needed for rates</StatusBadge>
          )}
        </dd>
        <dt>Without a label</dt>
        <dd>{summary.missing_labels} ({summary.cancelled} cancelled, {summary.unavailable} no actual departure reported) — never scored</dd>
        <dt>Delayed means</dt>
        <dd>departed at least {summary.delay_threshold_minutes} min after the schedule known at prediction time</dd>
      </dl>
      {groups.length > 0 && (
        <div className="table-wrap">
        <table className="table table--compact" data-testid="input-groups">
          <thead>
            <tr><th>Inputs</th><th>Predictions</th><th>With outcome</th><th>Delayed / on time</th><th>Waiting</th><th>No label</th></tr>
          </thead>
          <tbody>
            {groups.map((g) => (
              <tr key={g.inputs} data-group={g.inputs}>
                <th>{g.inputs === 'ALL' ? 'All' : g.inputs === 'OBSERVED_ONLY' ? 'Fully observed inputs' : 'With imputed inputs'}</th>
                <td>{g.predictions}</td>
                <td>{g.labelled}{!g.sufficient && g.labelled > 0 ? ' (too few for rates)' : ''}</td>
                <td>{g.delayed} / {g.on_time}</td>
                <td>{g.pending}</td>
                <td>{g.missing_labels}</td>
              </tr>
            ))}
          </tbody>
        </table>
        </div>
      )}
      <h3 className="details__label">Classification: delayed or not (threshold {summary.decision_threshold})</h3>
      <table className="table table--compact" data-testid="confusion-matrix">
        <caption className="details__muted">
          Labelled flights only{summary.sufficient ? '' : ` — counts, not evidence of reliability (fewer than ${summary.min_labels_for_metrics})`}
        </caption>
        <thead>
          <tr><th /><th>Actually delayed</th><th>Actually on time</th></tr>
        </thead>
        <tbody>
          <tr><th>Predicted delayed</th><td>{c.true_positive}</td><td>{c.false_positive}</td></tr>
          <tr><th>Predicted on time</th><td>{c.false_negative}</td><td>{c.true_negative}</td></tr>
        </tbody>
      </table>
      <dl className="kv kv--wide" data-testid="evaluation-rates">
        <dt>Accuracy</dt><dd>{rate(summary.accuracy, summary)}</dd>
        <dt>Base rate (share delayed)</dt><dd>{rate(summary.base_rate, summary)}</dd>
        <dt>Precision</dt><dd>{rate(summary.precision, summary)}</dd>
        <dt>Recall</dt><dd>{rate(summary.recall, summary)}</dd>
        <dt>F1</dt><dd>{score(summary.f1, summary)}</dd>
        <dt>ROC-AUC</dt>
        <dd>{score(summary.roc_auc, summary)}{summary.roc_auc === null
          ? ` (needs both classes, at least ${summary.min_per_class_for_auc} each)` : ''}</dd>
        <dt>Brier score</dt><dd>{score(summary.brier_score, summary)}</dd>
      </dl>
      <h3 className="details__label">Regression: delay in minutes</h3>
      <p className="details__muted" data-testid="regression-metrics">MAE / RMSE: {summary.regression_metrics}</p>
      {summary.notes.length > 0 && (
        <ul className="plain-list" data-testid="evaluation-notes">
          {summary.notes.map((note) => <li key={note} className="details__muted">{note}</li>)}
        </ul>
      )}
    </div>
  );
}

/** Presentational: every model input of one prediction — value, source, category and why it was used. */
export function InputsDetail({ evaluation }: { evaluation: Evaluation }) {
  const rows = inputRows(evaluation);
  return (
    <table className="table table--compact" data-testid={`inputs-${evaluation.evaluation_id}`}>
      <thead>
        <tr><th>Input</th><th>Value used</th><th>Source</th><th>Category</th><th>Why this value</th></tr>
      </thead>
      <tbody>
        {rows.map((r) => (
          <tr key={r.feature} data-feature={r.feature} data-category={r.category}>
            <td>{r.label}</td>
            <td className="table__strong">{r.value}</td>
            <td>{r.source}</td>
            <td><StatusBadge tone={r.category === 'Imputed' ? 'warning' : 'neutral'}>{r.category}</StatusBadge></td>
            <td className="details__muted">{r.reason}</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

/** Presentational: one row per recorded prediction; its inputs open in a detail row. */
export function PredictionsTable({ predictions, initiallyExpanded = [] }: {
  predictions: Evaluation[];
  initiallyExpanded?: string[];
}) {
  const [expanded, setExpanded] = useState<string[]>(initiallyExpanded);
  if (predictions.length === 0) {
    return <EmptyState title="No predictions recorded yet" detail="Look up a scheduled flight and record a prediction before it departs." />;
  }
  const toggle = (id: string) => setExpanded((ids) => (ids.includes(id) ? ids.filter((x) => x !== id) : [...ids, id]));
  return (
    <div className="table-wrap">
      <table className="table" data-testid="predictions-table">
        <thead>
          <tr>
            <th>Flight</th><th>Route</th><th>Scheduled departure</th><th>Prediction recorded</th><th>Probability</th>
            <th>Inputs</th><th>Outcome</th><th>Actual departure</th>
          </tr>
        </thead>
        <tbody>
          {predictions.map((e) => {
            const imputed = Object.values(e.feature_provenance).filter(isImputed).length;
            const open = expanded.includes(e.evaluation_id);
            return (
              <Fragment key={e.evaluation_id}>
                <tr>
                  <td className="table__strong">{e.flight_iata}<div className="details__muted">{e.flight_date}</div></td>
                  <td>{e.departure_iata} → {e.arrival_iata}</td>
                  <td><AirportTime instant={e.scheduled_departure} zone={e.departure_timezone} /></td>
                  <td title={`Model ${e.model_version}`}>
                    <AirportTime instant={e.predicted_at} zone={e.departure_timezone} />
                    <div className="details__muted">{leadTime(e.predicted_at, e.scheduled_departure)}</div>
                  </td>
                  <td>{probability(e.delay_probability)} {e.predicted_delayed ? '(delay)' : '(on time)'}</td>
                  <td>
                    <button type="button" className="button button--ghost button--small" onClick={() => toggle(e.evaluation_id)}
                      aria-expanded={open} aria-controls={`inputs-row-${e.evaluation_id}`}>
                      {open ? <LuChevronDown aria-hidden /> : <LuChevronRight aria-hidden />}
                      {imputed === 0 ? 'All observed' : `${imputed} imputed`}
                    </button>
                  </td>
                  <td>
                    <StatusBadge tone={outcomeTone(e)}>{outcomeLabel(e.outcome_status)}</StatusBadge>
                    {e.outcome_note && <div className="details__muted">{e.outcome_note}</div>}
                  </td>
                  <td>
                    {e.actual_departure && <AirportTime instant={e.actual_departure} zone={e.departure_timezone} />}
                    <div className={e.actual_departure ? 'details__muted' : undefined}>{actualDelayLabel(e)}</div>
                  </td>
                </tr>
                {open && (
                  <tr id={`inputs-row-${e.evaluation_id}`}>
                    <td colSpan={8}><InputsDetail evaluation={e} /></td>
                  </tr>
                )}
              </Fragment>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
