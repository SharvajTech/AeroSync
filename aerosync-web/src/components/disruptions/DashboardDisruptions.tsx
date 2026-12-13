import { useMemo } from 'react';
import { LuArrowRight } from 'react-icons/lu';
import { disruptionApi } from '../../api/disruptions';
import type { NetworkDisruption, OperationalEvent } from '../../api/types';
import { useLiveQuery } from '../../hooks/useLiveQuery';
import { useLiveRefresh, useLiveStatus } from '../../state/LiveEvents';
import { titleCase } from '../../utils/format';
import { changesDisruptionList, hopLabel, sortNetworkDisruptions } from '../../utils/propagation';
import { Card } from '../common/Card';
import { StatusBadge } from '../common/StatusBadge';
import { ErrorState, LoadingState } from '../common/States';
import { disruptionTone } from '../operations/DisruptionsPanel';
import { ActivityList, LiveIndicator } from './ActivityFeed';

/** What the dashboard shows of shared disruptions at the selected airport. */
export function dashboardItems(rows: NetworkDisruption[], limit = 5): { open: NetworkDisruption[]; awaiting: number; decisions: number } {
  const open = sortNetworkDisruptions(rows).filter((r) => r.status !== 'RESOLVED');
  return {
    open: open.slice(0, limit),
    awaiting: open.reduce((sum, r) => sum + (r.pending_for_me ?? 0), 0),
    decisions: rows.reduce((sum, r) => sum + (r.decisions_visible ?? 0), 0),
  };
}

export function DashboardDisruptionsView({ rows, events, now, onOpen, onAll }: {
  rows: NetworkDisruption[];
  events: OperationalEvent[];
  now: Date;
  onOpen: (row: NetworkDisruption) => void;
  onAll: () => void;
}) {
  const { open, awaiting, decisions } = dashboardItems(rows);
  return (
    <div className="dashboard-disruptions">
      <div className="dashboard-disruptions__list">
        <p className="details__muted" data-testid="dashboard-disruption-counts">
          {open.length === 0 ? 'No active disruption reaches this airport.' : `${open.length} active`} · {awaiting} proposal{awaiting === 1 ? '' : 's'} awaiting you · {decisions} decision{decisions === 1 ? '' : 's'} recorded
        </p>
        <ul className="plain-list">
          {open.map((row) => (
            <li key={row.id} className="dashboard-disruptions__item">
              <button type="button" className="row-link" onClick={() => onOpen(row)}>
                <span className="code">{row.flight_number ?? `#${row.id}`}</span>
              </button>{' '}
              {row.origin_airport} → {row.destination_airport} · {titleCase(row.type)}
              {row.delay_minutes ? ` · ${row.delay_minutes} min` : ''}{' '}
              <StatusBadge tone={disruptionTone(row.status)}>{titleCase(row.status)}</StatusBadge>{' '}
              {row.my_hop != null && <span className="text-muted">{hopLabel(row.my_hop)}</span>}{' '}
              {row.pending_for_me > 0 && <StatusBadge tone="warning">{row.pending_for_me} to decide</StatusBadge>}
            </li>
          ))}
        </ul>
        <button type="button" className="button button--ghost button--small" onClick={onAll}>
          All disruptions <LuArrowRight aria-hidden />
        </button>
      </div>
      <div className="dashboard-disruptions__activity">
        <h3 className="details__label">Recent activity</h3>
        <ActivityList events={events.slice(0, 5)} now={now} />
      </div>
    </div>
  );
}

/** Dashboard card: active shared disruptions, proposals awaiting the user, decisions and recent activity. */
export function DashboardDisruptions({ airport, onOpen, onAll }: {
  airport: string;
  onOpen: (row: NetworkDisruption) => void;
  onAll: () => void;
}) {
  const live = useLiveStatus();
  const refresh = useLiveRefresh(changesDisruptionList, [airport]);
  const list = useLiveQuery(`dash-disruptions:${airport}`, () => disruptionApi.list(airport), refresh.token);
  const activity = useLiveQuery(`dash-activity:${airport}`, () => disruptionApi.activity(airport, 0, 5), refresh.token);
  const events = useMemo(() => activity.data?.items ?? [], [activity.data]);

  return (
    <Card title="Shared disruptions" actions={<LiveIndicator status={live.status} detail={live.detail} />} className="dashboard-disruptions-card">
      {list.loading && !list.data ? <LoadingState label="Loading disruptions…" /> : null}
      {list.error && !list.data ? <ErrorState error={list.error} onRetry={list.reload} /> : null}
      {list.data && <DashboardDisruptionsView rows={list.data} events={events} now={new Date()} onOpen={onOpen} onAll={onAll} />}
    </Card>
  );
}
