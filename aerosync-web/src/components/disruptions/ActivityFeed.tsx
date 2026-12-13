import { LuRadio, LuWifiOff } from 'react-icons/lu';
import type { OperationalEvent, Page, ProposalDecisionRecord } from '../../api/types';
import type { StreamStatus } from '../../realtime/eventStream';
import { actionLabel, eventLabel, eventTone, proposalTone } from '../../utils/propagation';
import { titleCase } from '../../utils/format';
import { ago } from '../../utils/liveData';
import { StatusBadge } from '../common/StatusBadge';

export function Pager({ page, onPage }: { page: Page<unknown>; onPage: (page: number) => void }) {
  const pages = Math.max(1, Math.ceil(page.total / Math.max(1, page.size)));
  if (page.total <= page.size && page.page === 0) return null;
  return (
    <div className="pagination">
      <span className="text-muted">
        {page.total === 0 ? 0 : page.page * page.size + 1}–{Math.min(page.total, (page.page + 1) * page.size)} of {page.total}
      </span>
      <button type="button" className="button button--ghost button--small" disabled={page.page === 0} onClick={() => onPage(page.page - 1)}>
        Previous
      </button>
      <button type="button" className="button button--ghost button--small" disabled={page.page >= pages - 1} onClick={() => onPage(page.page + 1)}>
        Next
      </button>
    </div>
  );
}

/** Persisted operator activity, newest first (the same records the live stream announces). */
export function ActivityList({ events, now, onOpenDisruption }: {
  events: OperationalEvent[];
  now: Date;
  onOpenDisruption?: (id: number) => void;
}) {
  if (events.length === 0) return <p className="details__muted">No activity yet.</p>;
  return (
    <ol className="timeline" data-testid="activity-list">
      {events.map((event) => (
        <li key={event.id} className="timeline__item">
          <span className={`timeline__dot timeline__dot--${eventTone(event.type)}`} aria-hidden />
          <div className="timeline__body">
            <div className="timeline__head">
              <StatusBadge tone={eventTone(event.type)}>{eventLabel(event.type)}</StatusBadge>
              {event.airport && <span className="code">{event.airport}</span>}
              {typeof event.hop === 'number' && <span className="text-muted">hop {event.hop}</span>}
              <span className="text-muted" title={event.created_at}>{ago(event.created_at, now)}</span>
            </div>
            <div className="timeline__summary">{event.summary}</div>
            <div className="details__muted">
              {event.actor ? `by ${event.actor}` : ''}
              {event.disruption_id && onOpenDisruption ? (
                <button type="button" className="link-button" onClick={() => onOpenDisruption(event.disruption_id as number)}>
                  Disruption #{event.disruption_id}
                </button>
              ) : null}
            </div>
          </div>
        </li>
      ))}
    </ol>
  );
}

/** Approval history: every decision, including rejections and system supersessions. */
export function DecisionHistory({ items, now }: { items: ProposalDecisionRecord[]; now: Date }) {
  if (items.length === 0) return <p className="details__muted">No decisions yet.</p>;
  return (
    <div className="table-wrap">
      <table className="table" data-testid="decision-history">
        <thead>
          <tr>
            <th>When</th>
            <th>Airport</th>
            <th>Proposal</th>
            <th>Decision</th>
            <th>By</th>
            <th>Reason</th>
          </tr>
        </thead>
        <tbody>
          {items.map((d) => (
            <tr key={d.id}>
              <td title={d.created_at}>{ago(d.created_at, now)}</td>
              <td><span className="code">{d.airport}</span> <span className="text-muted">hop {d.hop}</span></td>
              <td>
                {actionLabel(d.action_type)}
                <div className="details__muted">{d.proposal_title} · v{d.proposal_version}</div>
              </td>
              <td><StatusBadge tone={proposalTone(d.decision)}>{titleCase(d.decision)}</StatusBadge></td>
              <td>{d.actor}</td>
              <td>{d.reason ?? '—'}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

const LIVE_TEXT: Record<StreamStatus, string> = {
  connecting: 'Connecting to live updates…',
  live: 'Live',
  reconnecting: 'Reconnecting…',
  forbidden: 'Live updates refused',
  stopped: 'Live updates off',
};

/** Connection state of the shared event stream. */
export function LiveIndicator({ status, detail }: { status: StreamStatus; detail?: string | null }) {
  const live = status === 'live';
  return (
    <span
      className={`live-indicator live-indicator--${status}`}
      data-testid="live-indicator"
      title={detail ?? (live ? 'Changes by other operators appear here automatically' : 'Changes still reach the server; this view refreshes when the connection is back')}
    >
      {live ? <LuRadio aria-hidden /> : <LuWifiOff aria-hidden />} {LIVE_TEXT[status]}
    </span>
  );
}
