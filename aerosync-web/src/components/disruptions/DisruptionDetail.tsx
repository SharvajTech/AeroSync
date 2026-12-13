import { useCallback, useMemo, useState } from 'react';
import { LuArrowLeft, LuCircleCheck, LuRefreshCw } from 'react-icons/lu';
import { ApiError, conflictTitle, describeError } from '../../api/client';
import { disruptionApi } from '../../api/disruptions';
import type { NetworkDisruption, NetworkProposal, PropagationTree } from '../../api/types';
import { useLiveQuery } from '../../hooks/useLiveQuery';
import { useLiveRefresh, useLiveStatus } from '../../state/LiveEvents';
import { clockInZone, titleCase } from '../../utils/format';
import { ago, severityTone } from '../../utils/liveData';
import {
  actionLabel,
  concernsDisruption,
  eventLabel,
  hopLabel,
  involvementLabel,
  localImpact,
  myAirports,
  proposalStatusLabel,
  proposalTone,
  sortProposals,
  upstreamDecisions,
  withDecisionResults,
} from '../../utils/propagation';
import { Card } from '../common/Card';
import { StatusBadge } from '../common/StatusBadge';
import { EmptyState, ErrorState, LoadingState } from '../common/States';
import { disruptionTone } from '../operations/DisruptionsPanel';
import { ActivityList, DecisionHistory, LiveIndicator, Pager } from './ActivityFeed';
import { PropagationGraph } from './PropagationGraph';
import { ProposalCard, type DecisionOutcome } from './ProposalCard';

const TIME_ZONE = 'Asia/Kolkata';

/** Outcome shown on a proposal after an accept/reject/execute request. */
export function outcomeFor(action: 'accept' | 'reject' | 'execute', result: NetworkProposal | null, error: unknown): DecisionOutcome {
  if (result) {
    if (action === 'accept') {
      return {
        kind: 'success',
        title: 'Accepted.',
        detail: result.executable
          ? 'Downstream airports now plan with this decision. Nothing is changed on the flights until it is executed.'
          : 'Downstream airports now plan with this decision. This is advisory: arrange it outside AeroSync.',
      };
    }
    if (action === 'reject') return { kind: 'success', title: 'Rejected.', detail: 'The rejection and its reason are in the history.' };
    return { kind: 'success', title: 'Executed.', detail: 'The shared flight records were updated; every airport sees the change.' };
  }
  if (error instanceof ApiError && error.kind === 'conflict') {
    return { kind: 'conflict', title: conflictTitle(error.code), detail: `${error.message} The latest state has been loaded.` };
  }
  const { title, detail } = describeError(error);
  return { kind: 'error', title: `${title}.`, detail };
}

/**
 * One shared disruption as an operator of one or more involved airports sees
 * it: summary, airports and hops, the connected flights, upstream decisions,
 * local impact, this airport's proposals with Accept/Reject/Execute, the
 * approval history and the activity. Everything is read from the backend
 * and read again when another operator changes it.
 */
export function DisruptionDetail({ id, selectedAirport, canOperate, onBack, onOpenFlight }: {
  id: number;
  /** The airport selected in the top bar (its proposals are shown first). */
  selectedAirport: string;
  canOperate: boolean;
  onBack: () => void;
  onOpenFlight?: (flightId: string) => void;
}) {
  const live = useLiveStatus();
  const refresh = useLiveRefresh((event) => concernsDisruption(event, id), [id]);
  const [historyPage, setHistoryPage] = useState(0);
  const [activityPage, setActivityPage] = useState(0);
  const [nonce, setNonce] = useState(0);
  const token = refresh.token + nonce;

  const detail = useLiveQuery(`disruption:${id}`, () => disruptionApi.get(id), token);
  const tree = useLiveQuery(`propagation:${id}`, () => disruptionApi.propagation(id), token);
  const proposals = useLiveQuery(`proposals:${id}`, () => disruptionApi.proposals(id), token);
  const history = useLiveQuery(`history:${id}:${historyPage}`, () => disruptionApi.history(id, historyPage, 10), token);
  const activity = useLiveQuery(`activity:${id}:${activityPage}`, () => disruptionApi.disruptionActivity(id, activityPage, 10), token);

  const [busyId, setBusyId] = useState<number | null>(null);
  const [outcomes, setOutcomes] = useState<Record<number, DecisionOutcome>>({});
  // Proposals as the backend returned them from a decision (newer than the list until it is reloaded).
  const [returned, setReturned] = useState<Record<number, NetworkProposal>>({});
  const [regenerating, setRegenerating] = useState<string | null>(null);
  const [notice, setNotice] = useState<{ tone: 'success' | 'danger' | 'info'; text: string } | null>(null);
  const reloadAll = useCallback(() => setNonce((n) => n + 1), []);

  const decide = async (action: 'accept' | 'reject' | 'execute', proposal: NetworkProposal, text?: string) => {
    setBusyId(proposal.id);
    let result: NetworkProposal | null = null;
    let failure: unknown = null;
    try {
      if (action === 'accept') result = await disruptionApi.accept(proposal, text);
      else if (action === 'reject') result = await disruptionApi.reject(proposal, text ?? '');
      else result = await disruptionApi.execute(proposal);
    } catch (error) {
      failure = error;
    } finally {
      setBusyId(null);
    }
    const answer = result;
    if (answer) setReturned((previous) => ({ ...previous, [answer.id]: answer }));
    setOutcomes((previous) => ({ ...previous, [proposal.id]: outcomeFor(action, result, failure) }));
    reloadAll();
  };

  const regenerate = async (airport: string) => {
    setRegenerating(airport);
    setNotice(null);
    try {
      await disruptionApi.generate(id, airport);
      setNotice({ tone: 'info', text: `Proposals for ${airport} re-evaluated against the current state.` });
    } catch (error) {
      const { title, detail: text } = describeError(error);
      setNotice({ tone: 'danger', text: `${title}: ${text}` });
    } finally {
      setRegenerating(null);
      reloadAll();
    }
  };

  const resolve = async () => {
    setNotice(null);
    try {
      await disruptionApi.resolve(id, 'Resolved from the dashboard');
      setNotice({ tone: 'success', text: 'Disruption resolved. Pending proposals were closed; the history is kept.' });
    } catch (error) {
      const { title, detail: text } = describeError(error);
      setNotice({ tone: 'danger', text: `${title}: ${text}` });
    } finally {
      reloadAll();
    }
  };

  const d = detail.data;
  const mine = useMemo(() => (d ? myAirports(d) : []), [d]);
  const ownCodes = mine.map((a) => a.airport);

  if (detail.loading && !d) return <LoadingState label="Loading disruption…" />;
  if (detail.error && !d) {
    return (
      <>
        <BackButton onBack={onBack} />
        <ErrorState error={detail.error} onRetry={detail.reload} />
      </>
    );
  }
  if (!d) return null;

  const now = new Date();
  const current = withDecisionResults(proposals.data ?? [], returned);
  const ownProposals = current.filter((p) => ownCodes.includes(p.airport));
  const upstream = upstreamDecisions(current, ownCodes);
  const originController = canOperate && mine.some((a) => a.hop === 0 && a.can_operate);
  const orderedOwn = [...mine].sort((a, b) => Number(b.airport === selectedAirport) - Number(a.airport === selectedAirport) || a.hop - b.hop);

  return (
    <div className="disruption-detail" data-testid="disruption-detail">
      <div className="disruption-detail__bar">
        <BackButton onBack={onBack} />
        <LiveIndicator status={live.status} detail={live.detail} />
        {refresh.last && (
          <span className="details__muted" data-testid="last-update">
            Updated {ago(refresh.last.created_at, now)}: {eventLabel(refresh.last.type)}
            {refresh.last.actor ? ` by ${refresh.last.actor}` : ''}
          </span>
        )}
        <button type="button" className="icon-button icon-button--small" onClick={reloadAll} aria-label="Reload disruption" title="Reload">
          <LuRefreshCw aria-hidden />
        </button>
      </div>

      <SummaryCard disruption={d} />
      {notice && <p className={`notice notice--${notice.tone}`} role="status">{notice.text}</p>}

      <Card title="Airports reached" className="disruption-airports">
        <AirportsTable disruption={d} />
      </Card>

      <Card
        title={`Connected flights (up to ${d.propagation_max_depth ?? tree.data?.max_depth ?? 2} hops)`}
        actions={tree.refreshing ? <span className="details__muted">Refreshing…</span> : undefined}
      >
        {tree.loading && !tree.data ? <LoadingState label="Loading propagation…" /> : null}
        {tree.error && !tree.data ? <ErrorState error={tree.error} onRetry={tree.reload} /> : null}
        {tree.data && (
          <>
            {tree.data.propagation_note && <p className="details__muted">{tree.data.propagation_note}</p>}
            <PropagationGraph tree={tree.data} highlightAirports={ownCodes} timeZone={TIME_ZONE} />
            <FlightsTable tree={tree.data} onOpenFlight={onOpenFlight} />
          </>
        )}
      </Card>

      <div className="disruption-detail__columns">
        <div className="disruption-detail__main">
          {orderedOwn.length === 0 && (
            <Card title="Your proposals">
              <EmptyState title="None of your airports has proposals here" detail="You see this disruption because one of your flights is affected." />
            </Card>
          )}
          {orderedOwn.map((airport) => {
            const all = sortProposals(ownProposals.filter((p) => p.airport === airport.airport));
            const list = all.filter((p) => p.status !== 'SUPERSEDED');
            const superseded = all.filter((p) => p.status === 'SUPERSEDED');
            return (
              <Card
                key={airport.airport}
                title={`Proposals for ${airport.airport} · ${hopLabel(airport.hop)}`}
                className="proposals-card"
                actions={airport.can_operate && canOperate && d.status !== 'RESOLVED' ? (
                  <button
                    type="button"
                    className="button button--ghost button--small"
                    onClick={() => regenerate(airport.airport)}
                    disabled={regenerating !== null}
                    title="Re-evaluate against the current flights and upstream decisions (idempotent)"
                  >
                    <LuRefreshCw aria-hidden /> {regenerating === airport.airport ? 'Re-evaluating…' : 'Re-evaluate'}
                  </button>
                ) : undefined}
              >
                {!canOperate && (
                  <p className="notice notice--info" data-testid="read-only-notice">Your role is read-only: you can review proposals but not decide them.</p>
                )}
                {airport.proposal_note && <p className="details__muted">{airport.proposal_note}</p>}
                {proposals.loading && !proposals.data ? <LoadingState label="Loading proposals…" /> : null}
                {proposals.error && !proposals.data ? <ErrorState error={proposals.error} onRetry={proposals.reload} /> : null}
                {proposals.data && all.length === 0 && (
                  <EmptyState title="No proposals" detail={airport.proposal_status === 'NONE_NEEDED' ? 'No action is needed at this airport.' : undefined} />
                )}
                <div className="proposal-list">
                  {list.map((proposal) => (
                    <ProposalCard
                      key={proposal.id}
                      proposal={proposal}
                      tree={tree.data}
                      busy={busyId === proposal.id}
                      outcome={outcomes[proposal.id] ?? null}
                      onAccept={(p, note) => decide('accept', p, note)}
                      onReject={(p, reason) => decide('reject', p, reason)}
                      onExecute={(p) => decide('execute', p)}
                    />
                  ))}
                </div>
                {superseded.length > 0 && (
                  <details className="superseded" data-testid="superseded-proposals">
                    <summary>
                      {superseded.length} superseded proposal{superseded.length === 1 ? '' : 's'} (kept for the audit trail)
                    </summary>
                    <div className="proposal-list">
                      {superseded.map((proposal) => (
                        <ProposalCard key={proposal.id} proposal={proposal} tree={tree.data} outcome={outcomes[proposal.id] ?? null} />
                      ))}
                    </div>
                  </details>
                )}
              </Card>
            );
          })}
        </div>
        <div className="disruption-detail__side">
          <Card title="Upstream decisions">
            <UpstreamList proposals={upstream} />
          </Card>
          {tree.data && orderedOwn.length > 0 && (
            <Card title={`Local impact at ${orderedOwn[0].airport}`}>
              <LocalImpact tree={tree.data} airport={orderedOwn[0].airport} />
            </Card>
          )}
          {originController && d.status !== 'RESOLVED' && (
            <Card title="Close the disruption">
              <p className="details__muted">Controllers of the origin airport close it once handled. Pending proposals are closed; decisions stay in the history.</p>
              <button type="button" className="button button--outline button--small" onClick={resolve}>
                <LuCircleCheck aria-hidden /> Mark resolved
              </button>
            </Card>
          )}
        </div>
      </div>

      <Card title="Approval history">
        {history.error && !history.data ? <ErrorState error={history.error} onRetry={history.reload} /> : null}
        {history.data && (
          <>
            <DecisionHistory items={history.data.items} now={now} />
            <Pager page={history.data} onPage={setHistoryPage} />
          </>
        )}
      </Card>
      <Card title="Activity">
        {activity.error && !activity.data ? <ErrorState error={activity.error} onRetry={activity.reload} /> : null}
        {activity.data && (
          <>
            <ActivityList events={activity.data.items} now={now} />
            <Pager page={activity.data} onPage={setActivityPage} />
          </>
        )}
      </Card>
    </div>
  );
}

function BackButton({ onBack }: { onBack: () => void }) {
  return (
    <button type="button" className="button button--ghost button--small" onClick={onBack}>
      <LuArrowLeft aria-hidden /> All disruptions
    </button>
  );
}

export function SummaryCard({ disruption: d }: { disruption: NetworkDisruption }) {
  return (
    <Card
      title={`${d.flight_number ?? 'Flight'} · ${titleCase(d.type)}`}
      actions={
        <>
          <StatusBadge tone={disruptionTone(d.status)}>{titleCase(d.status)}</StatusBadge>
          {d.severity && <StatusBadge tone={severityTone(d.severity)}>{titleCase(d.severity)}</StatusBadge>}
        </>
      }
    >
      <dl className="kv kv--wide disruption-summary" data-testid="disruption-summary">
        <div className="kv__row"><dt>Route</dt><dd>{d.origin_airport ?? '—'} → {d.destination_airport ?? '—'}</dd></div>
        <div className="kv__row"><dt>Expected delay</dt><dd>{d.delay_minutes != null ? `${d.delay_minutes} min` : '—'}</dd></div>
        <div className="kv__row"><dt>Origin airport</dt><dd>{d.origin_airport ?? '—'}</dd></div>
        <div className="kv__row"><dt>Reported</dt><dd>{d.reported_by ?? titleCase(d.detection_source ?? 'unknown')}{d.detected_at ? ` · ${d.detected_at.replace('T', ' ').slice(0, 16)}` : ''}</dd></div>
        <div className="kv__row"><dt>Propagation</dt><dd>{titleCase(d.propagation_status ?? 'PENDING')} · max depth {d.propagation_max_depth ?? '—'} · {d.affected_flights ?? 0} flights</dd></div>
        <div className="kv__row"><dt>Your hop</dt><dd>{d.my_hop != null ? hopLabel(d.my_hop) : 'Not one of your airports'}</dd></div>
      </dl>
      {d.description && <p className="disruption__description">{d.description}</p>}
      {d.propagation_status === 'FAILED' && (
        <p className="notice notice--danger" role="alert">Propagation failed: {d.propagation_note ?? 'see the activity'}. The disruption is kept; an origin controller can re-evaluate.</p>
      )}
    </Card>
  );
}

export function AirportsTable({ disruption }: { disruption: NetworkDisruption }) {
  const rows = disruption.airports ?? [];
  if (rows.length === 0) return <p className="details__muted">Propagation has not reached any airport yet.</p>;
  return (
    <div className="table-wrap">
      <table className="table" data-testid="airports-table">
        <thead>
          <tr>
            <th>Hop</th>
            <th>Airport</th>
            <th>Involvement</th>
            <th>Flights</th>
            <th>Max expected delay</th>
            <th>Proposals</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((a) => (
            <tr key={a.airport} className={a.mine ? 'is-selected' : undefined}>
              <td>{a.hop}</td>
              <td className="table__strong">
                {a.airport} {a.mine && <StatusBadge tone="info">Yours</StatusBadge>}
              </td>
              <td>{involvementLabel(a)}</td>
              <td>{a.affected_flights}</td>
              <td>{a.max_expected_delay_minutes ? `${a.max_expected_delay_minutes} min` : '—'}</td>
              <td>
                {a.mine ? (
                  <span>
                    {a.pending} pending · {a.accepted} accepted · {a.rejected} rejected · {a.executed} executed
                    {a.proposal_status && <span className="details__muted"> ({titleCase(a.proposal_status)})</span>}
                  </span>
                ) : (
                  <span className="text-muted">
                    {a.accepted + a.executed + a.rejected > 0
                      ? `${a.accepted} accepted · ${a.rejected} rejected · ${a.executed} executed`
                      : 'Decided by that airport'}
                  </span>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function FlightsTable({ tree, onOpenFlight }: { tree: PropagationTree; onOpenFlight?: (flightId: string) => void }) {
  const byId = new Map(tree.flights.map((f) => [f.flight_id, f]));
  return (
    <div className="table-wrap">
      <table className="table" data-testid="propagated-flights">
        <thead>
          <tr>
            <th>Hop</th>
            <th>Flight</th>
            <th>Route</th>
            <th>Departure</th>
            <th>Via</th>
            <th>Slack</th>
            <th>Expected delay</th>
            <th>Decisions</th>
          </tr>
        </thead>
        <tbody>
          {tree.flights.map((f) => {
            const parent = f.parent_flight_id ? byId.get(f.parent_flight_id) : undefined;
            return (
              <tr key={f.flight_id}>
                <td>{f.hop}</td>
                <td className="table__strong">
                  {onOpenFlight ? (
                    <button type="button" className="row-link" onClick={() => onOpenFlight(f.flight_id)}><span className="code">{f.flight_number}</span></button>
                  ) : f.flight_number}
                  <div className="details__muted">{f.aircraft_registration ?? ''} {f.aircraft_type ?? ''}</div>
                </td>
                <td>{f.origin} → {f.destination}</td>
                <td className="mono">{clockInZone(f.scheduled_departure, TIME_ZONE)}</td>
                <td>{parent ? `${titleCase(f.dependency_type ?? '')} from ${parent.flight_number}` : 'Origin flight'}</td>
                <td>{f.slack_minutes != null ? `${f.slack_minutes} min` : '—'}</td>
                <td className={f.expected_delay_minutes > 0 ? 'text-warning' : 'text-muted'}>
                  {f.expected_delay_minutes > 0 ? `${f.expected_delay_minutes} min` : 'absorbed'}
                  {f.impact_note && <div className="details__muted">{f.impact_note}</div>}
                </td>
                <td className="table__wrap">
                  {f.decisions.length === 0 ? <span className="text-muted">—</span> : f.decisions.map((dec) => (
                    <div key={dec.proposal_id}>
                      <StatusBadge tone={proposalTone(dec.status)}>{dec.airport}: {proposalStatusLabel(dec.status)}</StatusBadge>{' '}
                      <span className="details__muted">{actionLabel(dec.action_type)}</span>
                    </div>
                  ))}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

export function UpstreamList({ proposals }: { proposals: NetworkProposal[] }) {
  if (proposals.length === 0) {
    return <p className="details__muted" data-testid="no-upstream">No upstream decisions yet. Your proposals assume nothing has been decided upstream.</p>;
  }
  return (
    <ul className="plain-list upstream-list" data-testid="upstream-decisions">
      {proposals.map((p) => (
        <li key={p.id} className="upstream-list__item">
          <div>
            <span className="code">{p.airport}</span> <span className="text-muted">hop {p.hop}</span>{' '}
            <StatusBadge tone={proposalTone(p.status)}>{proposalStatusLabel(p.status)}</StatusBadge>
          </div>
          <div>{actionLabel(p.action_type)}: {p.title}</div>
          <div className="details__muted">
            {p.decided_by ? `${p.status === 'REJECTED' ? 'Rejected' : 'Accepted'} by ${p.decided_by}` : ''}
            {p.decision_reason ? ` — “${p.decision_reason}”` : ''}
            {p.executed_by ? ` · executed by ${p.executed_by}` : ''}
          </div>
        </li>
      ))}
    </ul>
  );
}

function LocalImpact({ tree, airport }: { tree: PropagationTree; airport: string }) {
  const { departures, arrivals } = localImpact(tree, airport);
  if (departures.length + arrivals.length === 0) return <p className="details__muted">No propagated flight departs from or arrives at {airport}.</p>;
  return (
    <dl className="kv">
      {departures.map((f) => (
        <div key={`d:${f.flight_id}`} className="kv__row">
          <dt>Departure {f.flight_number}</dt>
          <dd>{clockInZone(f.scheduled_departure, TIME_ZONE)} to {f.destination} · {f.expected_delay_minutes > 0 ? `+${f.expected_delay_minutes} min` : 'no delay'}</dd>
        </div>
      ))}
      {arrivals.map((f) => (
        <div key={`a:${f.flight_id}`} className="kv__row">
          <dt>Arrival {f.flight_number}</dt>
          <dd>{clockInZone(f.scheduled_arrival, TIME_ZONE)} from {f.origin} · {f.expected_delay_minutes > 0 ? `+${f.expected_delay_minutes} min` : 'no delay'}</dd>
        </div>
      ))}
    </dl>
  );
}
