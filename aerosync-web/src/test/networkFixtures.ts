import type {
  InvolvedAirport,
  NetworkDisruption,
  NetworkProposal,
  OperationalEvent,
  PropagatedFlight,
  PropagationTree,
} from '../api/types';

/** TEST ONLY: BOM -AI101-> BLR -AI102-> DEL -AI103-> HYD, one aircraft, max depth 2 (as in the backend tests). */
export const IDS = {
  ai101: '11111111-1111-1111-1111-111111111101',
  ai102: '11111111-1111-1111-1111-111111111102',
  ai103: '11111111-1111-1111-1111-111111111103',
};

export function involved(airport: string, hop: number, overrides: Partial<InvolvedAirport> = {}): InvolvedAirport {
  return {
    airport,
    hop,
    involvement: hop === 0 ? 'ORIGIN' : 'DEPARTURES_AND_ARRIVALS',
    affected_flights: 1,
    max_expected_delay_minutes: 120 - hop * 10,
    proposal_status: null,
    proposal_note: null,
    mine: false,
    can_operate: false,
    pending: 0,
    accepted: 0,
    rejected: 0,
    executed: 0,
    ...overrides,
  };
}

export function networkDisruption(overrides: Partial<NetworkDisruption> = {}): NetworkDisruption {
  return {
    id: 42,
    flight_number: 'AI101',
    flight_id: IDS.ai101,
    type: 'AIRCRAFT_FAULT',
    status: 'PROPOSED',
    severity: 'HIGH',
    confidence: 1,
    description: 'Aircraft fault on AI101 BOM→BLR: 120 min expected',
    delay_minutes: 120,
    origin_airport: 'BOM',
    destination_airport: 'BLR',
    detection_source: 'MANUAL',
    reported_by: 'bom.ops',
    detected_at: '2026-11-12T22:40:00',
    updated_at: '2026-11-12T22:40:05',
    workflow: 'NETWORK',
    propagation_status: 'COMPLETE',
    propagation_max_depth: 2,
    propagation_note: 'AI104 is beyond the maximum depth of 2',
    affected_flights: 3,
    airports: [
      involved('BOM', 0, { involvement: 'ORIGIN' }),
      involved('BLR', 1, { mine: true, can_operate: true, pending: 1, proposal_status: 'GENERATED' }),
      involved('DEL', 2),
    ],
    my_hop: 1,
    pending_for_me: 1,
    decisions_visible: 1,
    actionable: false,
    ...overrides,
  };
}

function flight(id: string, number: string, origin: string, destination: string, hop: number, departure: string, delay: number,
  parent: string | null): PropagatedFlight {
  return {
    flight_id: id,
    flight_number: number,
    origin,
    destination,
    scheduled_departure: departure,
    scheduled_arrival: departure,
    status: 'SCHEDULED',
    recorded_delay_minutes: 0,
    expected_delay_minutes: delay,
    hop,
    parent_flight_id: parent,
    dependency_type: parent ? 'AIRCRAFT_ROTATION' : null,
    path: [],
    slack_minutes: parent ? 10 : null,
    path_impact_weight: 1,
    impact_note: null,
    aircraft_registration: 'VT-AAA',
    aircraft_type: 'A320',
    decisions: [],
  };
}

export function propagationTree(): PropagationTree {
  return {
    disruption_id: 42,
    root_flight_id: IDS.ai101,
    max_depth: 2,
    propagation_status: 'COMPLETE',
    propagation_note: null,
    flights: [
      { ...flight(IDS.ai101, 'AI101', 'BOM', 'BLR', 0, '2026-11-08T21:30:00Z', 120, null),
        decisions: [{ proposal_id: 1, airport: 'BOM', hop: 0, action_type: 'DELAY_ADJUSTMENT', title: 'Re-time AI101', status: 'ACCEPTED' }] },
      flight(IDS.ai102, 'AI102', 'BLR', 'DEL', 1, '2026-11-09T00:00:00Z', 110, IDS.ai101),
      flight(IDS.ai103, 'AI103', 'DEL', 'HYD', 2, '2026-11-09T03:30:00Z', 100, IDS.ai102),
    ],
    edges: [
      { dependency_id: 'e1', source_flight_id: IDS.ai101, target_flight_id: IDS.ai102, type: 'AIRCRAFT_ROTATION', impact_weight: 0.95, minimum_connection_minutes: 35 },
      { dependency_id: 'e2', source_flight_id: IDS.ai102, target_flight_id: IDS.ai103, type: 'AIRCRAFT_ROTATION', impact_weight: 0.95, minimum_connection_minutes: 35 },
    ],
    airports: networkDisruption().airports ?? [],
  };
}

export function proposal(overrides: Partial<NetworkProposal> = {}): NetworkProposal {
  return {
    id: 7,
    disruption_id: 42,
    airport: 'BLR',
    hop: 1,
    revision: 2,
    action_type: 'DELAY_ADJUSTMENT',
    title: 'Re-time AI102 to 07:20',
    reason: 'AI102 waits for its aircraft (AI101, 120 min late) with 10 min of turnaround slack.',
    affected_flight_ids: [IDS.ai102],
    expected_impact: { flight_delay_minutes: 110, downstream_flights_delayed: 1 },
    trade_offs: ['Passengers of AI102 depart 110 min late'],
    constraints: [{ name: 'Schedule', status: 'OK', detail: 'Departure moves from 05:30 to 07:20' }],
    upstream_decisions: [
      { proposal_id: 1, airport: 'BOM', hop: 0, action_type: 'DELAY_ADJUSTMENT', title: 'Re-time AI101', status: 'ACCEPTED', decided_by: 'bom.ops', decided_at: '2026-11-12T17:12:00Z' },
    ],
    planned_changes: { kind: 'DELAY' },
    executable: true,
    status: 'PENDING',
    version: 0,
    created_at: '2026-11-12T17:12:01Z',
    updated_at: '2026-11-12T17:12:01Z',
    decided_at: null,
    decided_by: null,
    decision_reason: null,
    executed_at: null,
    executed_by: null,
    superseded_at: null,
    superseded_reason: null,
    can_decide: true,
    can_execute: false,
    ...overrides,
  };
}

export function event(id: number, type: string, overrides: Partial<OperationalEvent> = {}): OperationalEvent {
  return {
    id,
    type,
    disruption_id: 42,
    proposal_id: null,
    airport: 'BOM',
    hop: 0,
    actor: 'bom.ops',
    summary: `${type} summary`,
    payload: {},
    created_at: '2026-11-12T17:12:00Z',
    ...overrides,
  };
}
