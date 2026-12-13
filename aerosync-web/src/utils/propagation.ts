import type {
  DecisionKind,
  InvolvedAirport,
  NetworkDisruption,
  NetworkProposal,
  OperationalEvent,
  PropagatedFlight,
  PropagationTree,
  ProposalActionType,
  ProposalStatus,
} from '../api/types';
import { titleCase, type Tone } from './format';

export const ACTION_LABELS: Record<ProposalActionType, string> = {
  DELAY_ADJUSTMENT: 'Re-time departure',
  AIRCRAFT_SWAP: 'Aircraft swap',
  CONNECTION_HOLD: 'Hold for connection',
  PASSENGER_REBOOKING: 'Rebook passengers',
  CREW_REALLOCATION: 'Reassign crew',
  ARRIVAL_REPLAN: 'Re-plan arrival',
};

const SHORT_ACTION_LABELS: Record<ProposalActionType, string> = {
  DELAY_ADJUSTMENT: 'Re-time',
  AIRCRAFT_SWAP: 'Swap',
  CONNECTION_HOLD: 'Hold',
  PASSENGER_REBOOKING: 'Rebook',
  CREW_REALLOCATION: 'Crew',
  ARRIVAL_REPLAN: 'Arrival plan',
};

/** Compact action name for the diagram. */
export function shortActionLabel(type: string): string {
  return SHORT_ACTION_LABELS[type as ProposalActionType] ?? titleCase(type);
}

export function actionLabel(type: string): string {
  return ACTION_LABELS[type as ProposalActionType] ?? titleCase(type);
}

export function proposalTone(status: ProposalStatus | DecisionKind | string): Tone {
  switch (status) {
    case 'PENDING':
      return 'warning';
    case 'ACCEPTED':
      return 'info';
    case 'EXECUTED':
      return 'success';
    case 'REJECTED':
      return 'danger';
    default:
      return 'neutral';
  }
}

export function proposalStatusLabel(status: ProposalStatus | string): string {
  switch (status) {
    case 'PENDING':
      return 'Awaiting decision';
    case 'ACCEPTED':
      return 'Accepted (not executed)';
    case 'EXECUTED':
      return 'Executed';
    case 'REJECTED':
      return 'Rejected';
    case 'SUPERSEDED':
      return 'Superseded';
    default:
      return titleCase(status);
  }
}

export function involvementLabel(airport: Pick<InvolvedAirport, 'involvement' | 'hop'>): string {
  switch (airport.involvement) {
    case 'ORIGIN':
      return 'Origin of the disruption';
    case 'DEPARTURES':
      return 'Departures affected';
    case 'ARRIVALS':
      return 'Arrivals affected';
    case 'DEPARTURES_AND_ARRIVALS':
      return 'Departures and arrivals affected';
    default:
      return titleCase(String(airport.involvement));
  }
}

/** "Hop 0 · origin", "Hop 1", ... */
export function hopLabel(hop: number): string {
  return hop === 0 ? 'Hop 0 · origin' : `Hop ${hop}`;
}

/** The user's airports involved in the disruption, nearest to the origin first. */
export function myAirports(disruption: Pick<NetworkDisruption, 'airports'>): InvolvedAirport[] {
  return (disruption.airports ?? []).filter((a) => a.mine).sort((a, b) => a.hop - b.hop || a.airport.localeCompare(b.airport));
}

/** Airports where the user may decide (operations controller of an involved airport). */
export function decidableAirports(disruption: Pick<NetworkDisruption, 'airports'>): string[] {
  return myAirports(disruption).filter((a) => a.can_operate).map((a) => a.airport);
}

/** Decisions of other airports (upstream) the user can see, oldest hop first. */
export function upstreamDecisions(proposals: NetworkProposal[], ownAirports: string[]): NetworkProposal[] {
  const own = new Set(ownAirports);
  return proposals
    .filter((p) => !own.has(p.airport) && p.status !== 'PENDING')
    .sort((a, b) => a.hop - b.hop || a.airport.localeCompare(b.airport) || a.id - b.id);
}

/** Proposals of one airport: open ones first, then decided, superseded last; newest first within. */
/**
 * The loaded proposals with the copies the backend returned from a decision
 * merged in: per proposal the higher version wins, so the next decision always
 * sends the version the backend last returned, even before (or if) the reload
 * arrives, and an older reload never overwrites a newer answer.
 */
export function withDecisionResults(loaded: NetworkProposal[], returned: Record<number, NetworkProposal>): NetworkProposal[] {
  return loaded.map((p) => {
    const answer = returned[p.id];
    return answer && answer.version > p.version ? answer : p;
  });
}

export function sortProposals(proposals: NetworkProposal[]): NetworkProposal[] {
  const rank = (p: NetworkProposal) => (p.status === 'PENDING' ? 0 : p.status === 'ACCEPTED' ? 1 : p.status === 'SUPERSEDED' ? 3 : 2);
  return [...proposals].sort((a, b) => rank(a) - rank(b) || b.id - a.id);
}

/** Flights of the tree that depart from or arrive at the airport. */
export function localImpact(tree: PropagationTree, airport: string): { departures: PropagatedFlight[]; arrivals: PropagatedFlight[] } {
  return {
    departures: tree.flights.filter((f) => f.origin === airport),
    arrivals: tree.flights.filter((f) => f.destination === airport),
  };
}

/**
 * Flight numbers of the ids that are in the propagation tree; flights outside
 * it (a swap partner, for example) are counted, not shown as raw ids.
 */
export function flightNumbers(ids: string[], tree: PropagationTree | undefined): string[] {
  const byId = new Map((tree?.flights ?? []).map((f) => [f.flight_id, f.flight_number]));
  const known = ids.filter((id) => byId.has(id)).map((id) => byId.get(id) as string);
  const others = ids.length - known.length;
  return others > 0 ? [...known, `${others} other flight${others === 1 ? '' : 's'} (see the title)`] : known;
}

/** Short status for the diagram: "accepted", "executed", ... */
export function shortStatus(status: ProposalStatus | string): string {
  return status === 'ACCEPTED' ? 'accepted' : status === 'EXECUTED' ? 'executed' : status === 'REJECTED' ? 'rejected' : titleCase(status).toLowerCase();
}

/** Cuts text to `max` characters with an ellipsis (SVG text does not wrap). */
export function clip(text: string, max: number): string {
  return text.length <= max ? text : `${text.slice(0, Math.max(1, max - 1))}…`;
}

const IMPACT_LABELS: Record<string, string> = {
  flight_delay_minutes: 'Flight delay (min)',
  new_departure: 'New departure',
  downstream_flights_delayed: 'Downstream flights still delayed',
  max_downstream_delay_minutes: 'Largest downstream delay (min)',
  flight_delay_minutes_before: 'Delay before (min)',
  flight_delay_minutes_after: 'Delay after (min)',
  swap_flight_delay_minutes_after: 'Swap partner delay after (min)',
  delay_minutes_saved: 'Delay minutes saved',
  delay_avoided_minutes: 'Delay avoided (min)',
  downstream_flights_protected: 'Downstream flights protected',
  connection_protected: 'Connection protected',
  connecting_passengers: 'Connecting passengers',
  arrival_delay_minutes: 'Arrival delay (min)',
  expected_arrival: 'Expected arrival',
};

export function impactLabel(key: string): string {
  return IMPACT_LABELS[key] ?? titleCase(key);
}

/** Display value of an expected-impact entry (instants as local clock times). */
export function impactValue(value: unknown, timeZone = 'Asia/Kolkata'): string {
  if (value === null || value === undefined) return '—';
  if (typeof value === 'boolean') return value ? 'Yes' : 'No';
  if (typeof value === 'string' && /^\d{4}-\d{2}-\d{2}T/.test(value)) {
    const date = new Date(value);
    if (!Number.isNaN(date.getTime())) {
      return date.toLocaleString('en-GB', { timeZone, hour: '2-digit', minute: '2-digit', day: '2-digit', month: 'short' });
    }
  }
  return String(value);
}

export function constraintTone(status: string): Tone {
  if (status === 'OK') return 'success';
  if (status === 'NOT_AVAILABLE' || status === 'VIOLATED') return 'danger';
  if (status === 'INFO') return 'neutral';
  return 'warning';
}

// ── Connected-flight diagram ────────────────────────────────────────────

export interface LaidOutFlight {
  flight: PropagatedFlight;
  x: number;
  y: number;
}

export interface LaidOutEdge {
  id: string;
  from: LaidOutFlight;
  to: LaidOutFlight;
  type: string;
  path: string;
  labelX: number;
  labelY: number;
}

export interface PropagationLayout {
  width: number;
  height: number;
  columns: { hop: number; x: number; label: string; beyondLimit: boolean }[];
  nodes: LaidOutFlight[];
  edges: LaidOutEdge[];
  nodeWidth: number;
  nodeHeight: number;
}

export const NODE_WIDTH = 190;
export const NODE_HEIGHT = 74;
const COLUMN_GAP = 90;
const ROW_GAP = 22;
const PADDING = 16;
const HEADER = 34;

/**
 * Columns by hop (0 .. max depth, plus a greyed column for the first hop that
 * is not propagated), flights stacked by parent order so children sit near
 * their parent; edges are the dependencies between the propagated flights.
 */
export function layoutPropagation(tree: PropagationTree): PropagationLayout {
  const byHop = new Map<number, PropagatedFlight[]>();
  tree.flights.forEach((flight) => {
    const list = byHop.get(flight.hop) ?? [];
    list.push(flight);
    byHop.set(flight.hop, list);
  });
  const maxHop = Math.max(tree.max_depth, ...tree.flights.map((f) => f.hop), 0);
  const columnCount = maxHop + 2; // + the "not propagated" column
  const order = new Map<string, number>();
  const nodes: LaidOutFlight[] = [];
  let tallest = 0;
  for (let hop = 0; hop <= maxHop; hop += 1) {
    const flights = [...(byHop.get(hop) ?? [])].sort((a, b) => {
      const pa = a.parent_flight_id ? order.get(a.parent_flight_id) ?? 0 : 0;
      const pb = b.parent_flight_id ? order.get(b.parent_flight_id) ?? 0 : 0;
      return pa - pb || a.scheduled_departure.localeCompare(b.scheduled_departure) || a.flight_number.localeCompare(b.flight_number);
    });
    flights.forEach((flight, index) => {
      order.set(flight.flight_id, index);
      nodes.push({
        flight,
        x: PADDING + hop * (NODE_WIDTH + COLUMN_GAP),
        y: HEADER + PADDING + index * (NODE_HEIGHT + ROW_GAP),
      });
    });
    tallest = Math.max(tallest, flights.length);
  }
  const positions = new Map(nodes.map((n) => [n.flight.flight_id, n]));
  const edges: LaidOutEdge[] = [];
  tree.edges.forEach((edge) => {
    const from = positions.get(edge.source_flight_id);
    const to = positions.get(edge.target_flight_id);
    if (!from || !to) return;
    const x1 = from.x + NODE_WIDTH;
    const y1 = from.y + NODE_HEIGHT / 2;
    const x2 = to.x;
    const y2 = to.y + NODE_HEIGHT / 2;
    const bend = Math.max(30, (x2 - x1) / 2);
    edges.push({
      id: edge.dependency_id,
      from,
      to,
      type: edge.type,
      path: `M ${x1} ${y1} C ${x1 + bend} ${y1}, ${x2 - bend} ${y2}, ${x2} ${y2}`,
      labelX: (x1 + x2) / 2,
      labelY: (y1 + y2) / 2 - 6,
    });
  });
  const columns = Array.from({ length: columnCount }, (_, hop) => ({
    hop,
    x: PADDING + hop * (NODE_WIDTH + COLUMN_GAP),
    label: hop > tree.max_depth ? `Hop ${hop} · not propagated` : hopLabel(hop),
    beyondLimit: hop > tree.max_depth,
  }));
  return {
    width: PADDING * 2 + columnCount * NODE_WIDTH + (columnCount - 1) * COLUMN_GAP,
    height: HEADER + PADDING * 2 + Math.max(1, tallest) * (NODE_HEIGHT + ROW_GAP) - ROW_GAP,
    columns,
    nodes,
    edges,
    nodeWidth: NODE_WIDTH,
    nodeHeight: NODE_HEIGHT,
  };
}

// ── Events ──────────────────────────────────────────────────────────────

/** Event types that change what a disruption's detail view shows. */
export function concernsDisruption(event: OperationalEvent, disruptionId: number): boolean {
  return event.disruption_id === disruptionId;
}

/** Event types that change the list of disruptions or the counts in it. */
export function changesDisruptionList(event: OperationalEvent): boolean {
  return event.disruption_id !== null && event.disruption_id !== undefined;
}

export function eventTone(type: string): Tone {
  if (type.endsWith('FAILED') || type === 'PROPOSAL_REJECTED') return 'danger';
  if (type === 'PROPOSAL_EXECUTED') return 'success';
  if (type === 'PROPOSAL_ACCEPTED') return 'info';
  if (type === 'DISRUPTION_CREATED' || type === 'DISRUPTION_PROPAGATED') return 'warning';
  return 'neutral';
}

export function eventLabel(type: string): string {
  switch (type) {
    case 'DISRUPTION_CREATED':
      return 'Disruption reported';
    case 'DISRUPTION_PROPAGATED':
      return 'Propagated';
    case 'PROPAGATION_UPDATED':
      return 'Propagation updated';
    case 'PROPAGATION_FAILED':
      return 'Propagation failed';
    case 'DISRUPTION_STATUS_CHANGED':
      return 'Status changed';
    case 'PROPOSALS_GENERATED':
      return 'Proposals generated';
    case 'PROPOSAL_GENERATION_FAILED':
      return 'Proposal generation failed';
    case 'PROPOSALS_SUPERSEDED':
      return 'Proposals superseded';
    case 'PROPOSAL_ACCEPTED':
      return 'Proposal accepted';
    case 'PROPOSAL_REJECTED':
      return 'Proposal rejected';
    case 'PROPOSAL_EXECUTED':
      return 'Proposal executed';
    case 'DECISION_SUPERSEDED':
      return 'Decision superseded';
    default:
      return titleCase(type);
  }
}

/** Open (not resolved) disruptions first, then newest first. */
export function sortNetworkDisruptions(rows: NetworkDisruption[]): NetworkDisruption[] {
  const closed = (d: NetworkDisruption) => (d.status === 'RESOLVED' ? 1 : 0);
  return [...rows].sort((a, b) => closed(a) - closed(b) || b.id - a.id);
}
