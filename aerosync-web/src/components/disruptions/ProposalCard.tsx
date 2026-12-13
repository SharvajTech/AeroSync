import { useState } from 'react';
import { LuCircleCheck, LuCircleX, LuPlay, LuTriangleAlert } from 'react-icons/lu';
import type { NetworkProposal, PropagationTree } from '../../api/types';
import { titleCase } from '../../utils/format';
import {
  actionLabel,
  constraintTone,
  flightNumbers,
  impactLabel,
  impactValue,
  proposalStatusLabel,
  proposalTone,
} from '../../utils/propagation';
import { StatusBadge } from '../common/StatusBadge';

/** What the operator is doing with a proposal before the request is sent. */
export type DecisionMode = 'idle' | 'confirm-accept' | 'reject' | 'confirm-execute';

/** Result of the last request about a proposal (shown on its card). */
export interface DecisionOutcome {
  kind: 'success' | 'conflict' | 'error';
  title: string;
  detail?: string;
}

export const MAX_REASON_LENGTH = 1000;

/** A rejection reason the backend will accept (non-blank, at most 1000 characters). */
export function validRejectReason(reason: string): string | null {
  const text = reason.trim();
  if (!text) return 'Enter why the proposal is rejected; it is kept in the decision history.';
  if (text.length > MAX_REASON_LENGTH) return `At most ${MAX_REASON_LENGTH} characters.`;
  return null;
}

/**
 * One airport-specific proposal: action, flights, reason, expected benefit,
 * trade-offs, constraints, upstream decisions it assumes, status, and — for
 * the airport's controllers — Accept (after confirmation), Reject (with a
 * reason) and, once accepted, Execute for proposals AeroSync can carry out.
 */
export function ProposalCard({
  proposal,
  tree,
  busy = false,
  outcome = null,
  initialMode = 'idle',
  onAccept,
  onReject,
  onExecute,
}: {
  proposal: NetworkProposal;
  tree?: PropagationTree;
  /** A request about this proposal is running. */
  busy?: boolean;
  outcome?: DecisionOutcome | null;
  initialMode?: DecisionMode;
  onAccept?: (proposal: NetworkProposal, note: string) => void;
  onReject?: (proposal: NetworkProposal, reason: string) => void;
  onExecute?: (proposal: NetworkProposal) => void;
}) {
  const [mode, setMode] = useState<DecisionMode>(initialMode);
  const [note, setNote] = useState('');
  const [reason, setReason] = useState('');
  const [reasonError, setReasonError] = useState<string | null>(null);
  const pending = proposal.status === 'PENDING';
  const impact = Object.entries(proposal.expected_impact ?? {});
  const flights = flightNumbers(proposal.affected_flight_ids ?? [], tree);

  const submitReject = () => {
    const error = validRejectReason(reason);
    setReasonError(error);
    if (!error) onReject?.(proposal, reason.trim());
  };

  return (
    <article className={`proposal-card proposal-card--${proposal.status.toLowerCase()}`} data-testid={`proposal-${proposal.id}`}>
      <header className="proposal-card__head">
        <div>
          <div className="proposal-card__action">{actionLabel(proposal.action_type)}</div>
          <h3 className="proposal-card__title">{proposal.title}</h3>
        </div>
        <div className="proposal-card__badges">
          <StatusBadge tone={proposalTone(proposal.status)}>{proposalStatusLabel(proposal.status)}</StatusBadge>
          {proposal.executable ? (
            <StatusBadge tone="neutral" title="AeroSync can apply this to the flight records once accepted and executed">Executable</StatusBadge>
          ) : (
            <StatusBadge tone="warning" title="AeroSync cannot carry this out: it is a recommendation for the operator to arrange outside the system">
              Advisory · not executed by AeroSync
            </StatusBadge>
          )}
        </div>
      </header>
      <dl className="kv proposal-card__facts">
        <div className="kv__row"><dt>Airport</dt><dd>{proposal.airport} · hop {proposal.hop}</dd></div>
        <div className="kv__row"><dt>Flights</dt><dd>{flights.length ? flights.join(', ') : '—'}</dd></div>
        <div className="kv__row"><dt>Revision</dt><dd>{proposal.revision} <span className="text-muted">(version {proposal.version})</span></dd></div>
      </dl>
      <p className="proposal-card__reason">{proposal.reason}</p>
      {impact.length > 0 && (
        <section className="proposal-card__section">
          <h4 className="details__label">Expected impact</h4>
          <dl className="kv">
            {impact.map(([key, value]) => (
              <div key={key} className="kv__row"><dt>{impactLabel(key)}</dt><dd>{impactValue(value)}</dd></div>
            ))}
          </dl>
        </section>
      )}
      {proposal.trade_offs?.length > 0 && (
        <section className="proposal-card__section">
          <h4 className="details__label">Trade-offs</h4>
          <ul className="plain-list proposal-card__list">
            {proposal.trade_offs.map((t) => <li key={t}>{t}</li>)}
          </ul>
        </section>
      )}
      {proposal.constraints?.length > 0 && (
        <section className="proposal-card__section">
          <h4 className="details__label">Constraints checked</h4>
          <ul className="plain-list proposal-card__list">
            {proposal.constraints.map((c) => (
              <li key={`${c.name}:${c.detail}`}>
                <StatusBadge tone={constraintTone(c.status)}>{titleCase(c.status)}</StatusBadge> <strong>{c.name}</strong> — {c.detail}
              </li>
            ))}
          </ul>
        </section>
      )}
      <section className="proposal-card__section">
        <h4 className="details__label">Upstream decisions considered</h4>
        {proposal.upstream_decisions?.length ? (
          <ul className="plain-list proposal-card__list" data-testid="upstream-considered">
            {proposal.upstream_decisions.map((u) => (
              <li key={u.proposal_id}>
                <span className="code">{u.airport}</span> hop {u.hop}: {actionLabel(u.action_type)} — {proposalStatusLabel(u.status).toLowerCase()}
                {u.decided_by ? ` by ${u.decided_by}` : ''}
              </li>
            ))}
          </ul>
        ) : (
          <p className="details__muted">None: generated before any upstream airport decided.</p>
        )}
      </section>
      {(proposal.decided_by || proposal.executed_by || proposal.superseded_reason) && (
        <p className="details__muted proposal-card__trail">
          {proposal.decided_by && `${proposal.status === 'REJECTED' ? 'Rejected' : 'Accepted'} by ${proposal.decided_by}`}
          {proposal.decision_reason && ` — “${proposal.decision_reason}”`}
          {proposal.executed_by && ` · executed by ${proposal.executed_by}`}
          {proposal.superseded_reason && ` · superseded: ${proposal.superseded_reason}`}
        </p>
      )}

      {outcome && (
        <p className={`notice notice--${outcome.kind === 'success' ? 'success' : outcome.kind === 'conflict' ? 'warning' : 'danger'}`} role="status" data-testid="decision-outcome">
          {outcome.kind !== 'success' && <LuTriangleAlert aria-hidden />} <strong>{outcome.title}</strong>
          {outcome.detail ? ` ${outcome.detail}` : ''}
        </p>
      )}

      {proposal.can_decide && pending && (
        <div className="proposal-card__actions">
          {mode === 'idle' && (
            <>
              <button type="button" className="button button--primary button--small" onClick={() => setMode('confirm-accept')} disabled={busy} data-testid="accept">
                <LuCircleCheck aria-hidden /> Accept
              </button>
              <button type="button" className="button button--outline button--small" onClick={() => setMode('reject')} disabled={busy} data-testid="reject">
                <LuCircleX aria-hidden /> Reject
              </button>
            </>
          )}
          {mode === 'confirm-accept' && (
            <div className="confirm" role="group" aria-label="Confirm acceptance" data-testid="confirm-accept">
              <p className="confirm__text">
                Accept for <strong>{proposal.airport}</strong>? Accepting records the decision and informs downstream
                airports; it does not change any flight{proposal.executable ? ' until it is executed' : ''}, and it does not
                approve other airports’ proposals.
              </p>
              <input
                className="input input--small"
                placeholder="Note (optional)"
                aria-label="Acceptance note"
                value={note}
                maxLength={MAX_REASON_LENGTH}
                onChange={(event) => setNote(event.target.value)}
                disabled={busy}
              />
              <button type="button" className="button button--primary button--small" onClick={() => onAccept?.(proposal, note.trim())} disabled={busy} data-testid="confirm-accept-button">
                {busy ? 'Accepting…' : 'Confirm accept'}
              </button>
              <button type="button" className="button button--ghost button--small" onClick={() => setMode('idle')} disabled={busy}>Cancel</button>
            </div>
          )}
          {mode === 'reject' && (
            <div className="confirm" role="group" aria-label="Reject proposal" data-testid="reject-form">
              <label className="field">
                <span className="field__label">Reason (required, kept in the history)</span>
                <textarea
                  className={`input${reasonError ? ' input--invalid' : ''}`}
                  rows={2}
                  value={reason}
                  maxLength={MAX_REASON_LENGTH}
                  onChange={(event) => setReason(event.target.value)}
                  disabled={busy}
                  aria-invalid={reasonError ? true : undefined}
                />
              </label>
              {reasonError && <span className="field__error" role="alert">{reasonError}</span>}
              <button type="button" className="button button--outline button--small" onClick={submitReject} disabled={busy} data-testid="confirm-reject-button">
                {busy ? 'Rejecting…' : 'Reject proposal'}
              </button>
              <button type="button" className="button button--ghost button--small" onClick={() => { setMode('idle'); setReasonError(null); }} disabled={busy}>Cancel</button>
            </div>
          )}
        </div>
      )}

      {proposal.can_execute && (
        <div className="proposal-card__actions">
          {mode !== 'confirm-execute' ? (
            <button type="button" className="button button--secondary button--small" onClick={() => setMode('confirm-execute')} disabled={busy} data-testid="execute">
              <LuPlay aria-hidden /> Execute
            </button>
          ) : (
            <div className="confirm" role="group" aria-label="Confirm execution" data-testid="confirm-execute">
              <p className="confirm__text">
                Apply this to the shared flight records now? Every airport sees the change. If a flight changed since the
                proposal was made, nothing is applied.
              </p>
              <button type="button" className="button button--primary button--small" onClick={() => onExecute?.(proposal)} disabled={busy} data-testid="confirm-execute-button">
                {busy ? 'Executing…' : 'Confirm execute'}
              </button>
              <button type="button" className="button button--ghost button--small" onClick={() => setMode('idle')} disabled={busy}>Cancel</button>
            </div>
          )}
        </div>
      )}
      {!proposal.can_decide && pending && (
        <p className="details__muted" data-testid="read-only">Only operations controllers of {proposal.airport} can decide this proposal.</p>
      )}
    </article>
  );
}
