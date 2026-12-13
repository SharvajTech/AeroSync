import { useMemo, useState } from 'react';
import { LuCircleCheck, LuGitFork, LuPlus, LuRefreshCw, LuSiren, LuTriangleAlert } from 'react-icons/lu';
import { describeError } from '../api/client';
import { disruptionApi } from '../api/disruptions';
import { api, keys } from '../api/endpoints';
import type { NetworkDisruption, ReportNetworkDisruptionRequest } from '../api/types';
import { Card } from '../components/common/Card';
import { MetricCards, type Metric } from '../components/common/MetricCards';
import { EmptyState, ErrorState, LoadingState } from '../components/common/States';
import { ActivityList, LiveIndicator, Pager } from '../components/disruptions/ActivityFeed';
import { DisruptionDetail } from '../components/disruptions/DisruptionDetail';
import { DisruptionList } from '../components/disruptions/DisruptionList';
import { ReportNetworkDisruption } from '../components/disruptions/ReportNetworkDisruption';
import { PageHeader } from '../components/layout/PageHeader';
import type { RouteName } from '../hooks/useHashRoute';
import { useLiveQuery } from '../hooks/useLiveQuery';
import { useResource } from '../hooks/useResource';
import { useAirport } from '../state/AirportContext';
import { useLiveRefresh, useLiveStatus } from '../state/LiveEvents';
import { useOperatingDate } from '../state/OperatingDate';
import { changesDisruptionList, hopLabel, sortNetworkDisruptions } from '../utils/propagation';

type Navigate = (route: RouteName, params?: Record<string, string | null | undefined>) => void;

/** Counts for the metric cards (also used by the dashboard). */
export function disruptionCounts(rows: NetworkDisruption[]): { active: number; awaiting: number; propagated: number; resolved: number } {
  const open = rows.filter((r) => r.status !== 'RESOLVED');
  return {
    active: open.length,
    awaiting: open.reduce((sum, r) => sum + (r.pending_for_me ?? 0), 0),
    propagated: open.filter((r) => r.workflow === 'NETWORK' && (r.my_hop ?? 0) > 0).length,
    resolved: rows.length - open.length,
  };
}

/** Text after a report: where the disruption went. */
export function reportedText(d: NetworkDisruption, created: boolean): string {
  if (!created) return `This report was already received: showing disruption #${d.id} for ${d.flight_number ?? 'the flight'}.`;
  const reached = (d.airports ?? []).filter((a) => a.hop > 0).map((a) => `${a.airport} (${hopLabel(a.hop).toLowerCase()})`);
  return `Reported ${d.flight_number ?? 'the flight'}. ${reached.length ? `Reached ${reached.join(', ')}.` : 'No connected flight is affected.'} Each airport decides its own proposals.`;
}

export function DisruptionsPage({ params, navigate }: { params: Record<string, string>; navigate: Navigate }) {
  const { airport, user } = useAirport();
  const iata = airport.iata_code;
  const id = params.id && /^\d+$/.test(params.id) ? Number(params.id) : null;

  if (id !== null) {
    return (
      <>
        <PageHeader title={`Disruption #${id}`} subtitle="Shared across the airports it reaches through connected flights" />
        <DisruptionDetail
          id={id}
          selectedAirport={iata}
          canOperate={user.can_operate}
          onBack={() => navigate('disruptions')}
          onOpenFlight={(flightId) => navigate('network', { flight: flightId, view: 'affected' })}
        />
      </>
    );
  }
  return <DisruptionOverview iata={iata} canOperate={user.can_operate} navigate={navigate} />;
}

function DisruptionOverview({ iata, canOperate, navigate }: { iata: string; canOperate: boolean; navigate: Navigate }) {
  const { date } = useOperatingDate();
  const live = useLiveStatus();
  const refresh = useLiveRefresh(changesDisruptionList, [iata]);
  const [nonce, setNonce] = useState(0);
  const [activityPage, setActivityPage] = useState(0);
  const list = useLiveQuery(`network-disruptions:${iata}`, () => disruptionApi.list(iata), refresh.token + nonce);
  const activity = useLiveQuery(`activity:${iata}:${activityPage}`, () => disruptionApi.activity(iata, activityPage, 10), refresh.token + nonce);
  const operations = useResource(canOperate ? keys.airportOperations(iata, date) : null, () => api.airportOperations(iata, date));
  const [reporting, setReporting] = useState(false);
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<{ tone: 'success' | 'danger' | 'info'; text: string } | null>(null);

  const rows = useMemo(() => sortNetworkDisruptions(list.data ?? []), [list.data]);
  const counts = disruptionCounts(rows);
  const metrics: Metric[] = [
    { id: 'active', label: 'Active disruptions', value: list.data ? counts.active : undefined, icon: <LuSiren /> },
    { id: 'awaiting', label: 'Proposals awaiting you', value: list.data ? counts.awaiting : undefined, icon: <LuTriangleAlert /> },
    { id: 'propagated', label: 'Reached by propagation', value: list.data ? counts.propagated : undefined, icon: <LuGitFork />, hint: 'Started at another airport and reached yours through connected flights' },
    { id: 'resolved', label: 'Resolved', value: list.data ? counts.resolved : undefined, icon: <LuCircleCheck /> },
  ];

  const report = async (request: ReportNetworkDisruptionRequest) => {
    setBusy(true);
    setFeedback(null);
    try {
      const before = new Set((list.data ?? []).map((r) => r.id));
      const result = await disruptionApi.report(request);
      setReporting(false);
      setFeedback({ tone: 'success', text: reportedText(result, !before.has(result.id)) });
      setNonce((n) => n + 1);
      navigate('disruptions', { id: String(result.id) });
    } catch (error) {
      const { title, detail } = describeError(error);
      setFeedback({ tone: 'danger', text: `${title}: ${detail}` });
    } finally {
      setBusy(false);
    }
  };

  let body;
  if (list.loading && !list.data) body = <LoadingState label="Loading disruptions…" />;
  else if (list.error && !list.data) body = <ErrorState error={list.error} onRetry={list.reload} />;
  else if (rows.length === 0) {
    body = (
      <EmptyState
        title={`No disruptions reach ${iata}`}
        detail="Disruptions reported at this airport, and those that reach it through connected flights of other airports, appear here."
      />
    );
  } else {
    body = (
      <DisruptionList
        rows={rows}
        selectedAirport={iata}
        onOpen={(row) => (row.workflow === 'NETWORK' ? navigate('disruptions', { id: String(row.id) }) : navigate('operations'))}
      />
    );
  }

  return (
    <>
      <PageHeader
        title="Shared disruptions"
        subtitle={`Disruptions reaching ${iata}: reported here or propagated through connected flights from other airports`}
        actions={<LiveIndicator status={live.status} detail={live.detail} />}
      />
      <MetricCards metrics={metrics} loading={list.loading && !list.data} />
      <Card
        title="Disruptions"
        actions={
          <>
            {list.refreshing && <span className="details__muted">Refreshing…</span>}
            <button type="button" className="icon-button icon-button--small" onClick={() => setNonce((n) => n + 1)} aria-label="Refresh disruptions" title="Refresh now">
              <LuRefreshCw aria-hidden />
            </button>
            {canOperate && (
              <button type="button" className="button button--outline button--small" onClick={() => setReporting((v) => !v)} aria-expanded={reporting}>
                <LuPlus aria-hidden /> Report disruption
              </button>
            )}
          </>
        }
      >
        {!canOperate && (
          <p className="notice notice--info" data-testid="read-only-notice">Your role is read-only: you can follow disruptions and decisions but not report or decide.</p>
        )}
        {reporting && canOperate && (
          operations.loading && !operations.data ? <LoadingState label="Loading departures…" />
            : operations.error ? <ErrorState error={operations.error} onRetry={operations.reload} />
              : (
                <ReportNetworkDisruption
                  airport={iata}
                  departures={operations.data?.departures ?? []}
                  busy={busy}
                  onCancel={() => setReporting(false)}
                  onSubmit={report}
                />
              )
        )}
        {feedback && <p className={`notice notice--${feedback.tone}`} role="status">{feedback.text}</p>}
        {list.error && list.data ? <p className="notice notice--warning">Could not refresh: {describeError(list.error).detail}. Showing the last loaded list.</p> : null}
        {body}
      </Card>
      <Card title={`Operator activity at ${iata}`}>
        {activity.error && !activity.data ? <ErrorState error={activity.error} onRetry={activity.reload} /> : null}
        {activity.data && (
          <>
            <ActivityList events={activity.data.items} now={new Date()} onOpenDisruption={(id) => navigate('disruptions', { id: String(id) })} />
            <Pager page={activity.data} onPage={setActivityPage} />
          </>
        )}
      </Card>
    </>
  );
}
