import { getJson, postJson } from './client';
import type {
  NetworkDisruption,
  NetworkProposal,
  OperationalEvent,
  Page,
  PropagationTree,
  ProposalDecisionRecord,
  ProposalStatus,
  ReportNetworkDisruptionRequest,
} from './types';

/**
 * Stage 5: shared network disruptions, their propagation, the per-airport
 * proposals and decisions. Never cached: several operators change these at
 * the same time, so every read goes to the backend (the event stream says
 * when to read again). The backend authorizes every call; nothing here
 * filters by airport for security.
 */
export const disruptionApi = {
  /** GET /api/disruptions?view=summary&airport= — shared disruptions reaching the user's (selected) airport. */
  list(airport?: string | null): Promise<NetworkDisruption[]> {
    return getJson<NetworkDisruption[]>('/api/disruptions', { view: 'summary', airport });
  },

  /** GET /api/disruptions/{id} */
  get(id: number): Promise<NetworkDisruption> {
    return getJson<NetworkDisruption>(`/api/disruptions/${id}`);
  },

  /** GET /api/disruptions/{id}/propagation — flights by hop and the dependencies between them. */
  propagation(id: number): Promise<PropagationTree> {
    return getJson<PropagationTree>(`/api/disruptions/${id}/propagation`);
  },

  /** GET /api/disruptions/{id}/proposals?airport= — own proposals and visible upstream decisions. */
  proposals(id: number, airport?: string | null): Promise<NetworkProposal[]> {
    return getJson<NetworkProposal[]>(`/api/disruptions/${id}/proposals`, { airport });
  },

  /** POST /api/disruptions/{id}/proposals/generate?airport= — re-evaluates the airport's proposals (idempotent). */
  generate(id: number, airport: string): Promise<NetworkProposal[]> {
    return postJson<NetworkProposal[]>(`/api/disruptions/${id}/proposals/generate`, undefined, { airport });
  },

  /** GET /api/disruptions/{id}/history?page=&size= — decisions the user may see, newest first. */
  history(id: number, page = 0, size = 25): Promise<Page<ProposalDecisionRecord>> {
    return getJson<Page<ProposalDecisionRecord>>(`/api/disruptions/${id}/history`, { page, size });
  },

  /** GET /api/disruptions/{id}/activity?page=&size= */
  disruptionActivity(id: number, page = 0, size = 25): Promise<Page<OperationalEvent>> {
    return getJson<Page<OperationalEvent>>(`/api/disruptions/${id}/activity`, { page, size });
  },

  /** GET /api/activity?airport=&page=&size= — operator activity of the user's airports. */
  activity(airport?: string | null, page = 0, size = 25): Promise<Page<OperationalEvent>> {
    return getJson<Page<OperationalEvent>>('/api/activity', { airport, page, size });
  },

  /** GET /api/proposals?status=&airport= — proposals at the user's own airports. */
  myProposals(status: ProposalStatus = 'PENDING', airport?: string | null): Promise<NetworkProposal[]> {
    return getJson<NetworkProposal[]>('/api/proposals', { status, airport });
  },

  /** POST /api/disruptions — 201 new (propagated, proposals generated) or 200 when the key was seen before. */
  report(request: ReportNetworkDisruptionRequest): Promise<NetworkDisruption> {
    return postJson<NetworkDisruption>('/api/disruptions', request);
  },

  /** POST /api/proposals/{id}/accept — accepting does not execute anything. */
  accept(proposal: Pick<NetworkProposal, 'id' | 'version'>, note?: string): Promise<NetworkProposal> {
    return postJson<NetworkProposal>(`/api/proposals/${proposal.id}/accept`, decisionBody(proposal.version, note));
  },

  /** POST /api/proposals/{id}/reject — a reason is required and kept in the history. */
  reject(proposal: Pick<NetworkProposal, 'id' | 'version'>, reason: string): Promise<NetworkProposal> {
    return postJson<NetworkProposal>(`/api/proposals/${proposal.id}/reject`, decisionBody(proposal.version, reason));
  },

  /** POST /api/proposals/{id}/execute — applies an accepted, executable proposal to the flight records. */
  execute(proposal: Pick<NetworkProposal, 'id' | 'version'>): Promise<NetworkProposal> {
    return postJson<NetworkProposal>(`/api/proposals/${proposal.id}/execute`, decisionBody(proposal.version));
  },

  /** POST /api/disruptions/{id}/resolve — origin airport controllers close the disruption. */
  resolve(id: number, reason?: string): Promise<NetworkDisruption> {
    return postJson<NetworkDisruption>(`/api/disruptions/${id}/resolve`, reason ? { reason } : {});
  },
};

/** The version the operator saw goes back with every decision (409 if someone else changed it first). */
export function decisionBody(version: number, reason?: string): { version: number; reason?: string } {
  const text = reason?.trim();
  return text ? { version, reason: text } : { version };
}

/** A new idempotency key for one report (kept while the form is open, so a retry reuses it). */
export function newIdempotencyKey(random: () => string = defaultRandomId): string {
  return `web-${random()}`;
}

function defaultRandomId(): string {
  const cryptoApi = globalThis.crypto as Crypto | undefined;
  if (cryptoApi && typeof cryptoApi.randomUUID === 'function') return cryptoApi.randomUUID();
  return `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
}
