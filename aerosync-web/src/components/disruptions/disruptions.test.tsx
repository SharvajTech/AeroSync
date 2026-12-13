import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { ApiError } from '../../api/client';
import type { FlightMovement } from '../../api/types';
import { disruptionCounts, reportedText } from '../../pages/DisruptionsPage';
import { event, networkDisruption, proposal, propagationTree, involved } from '../../test/networkFixtures';
import { isShared } from '../operations/DisruptionsPanel';
import { ActivityList, DecisionHistory, LiveIndicator } from './ActivityFeed';
import { DashboardDisruptionsView, dashboardItems } from './DashboardDisruptions';
import { AirportsTable, outcomeFor, SummaryCard, UpstreamList } from './DisruptionDetail';
import { DisruptionList } from './DisruptionList';
import { PropagationGraph } from './PropagationGraph';
import { ProposalCard, validRejectReason } from './ProposalCard';
import { buildReport, reportableDepartures } from './ReportNetworkDisruption';

const NOW = new Date('2026-11-12T17:15:00Z');

describe('proposal card', () => {
  it('shows action, flights, reason, impact, trade-offs, constraints and the upstream decisions it assumes', () => {
    const html = renderToStaticMarkup(<ProposalCard proposal={proposal()} tree={propagationTree()} />);
    expect(html).toContain('Re-time departure');
    expect(html).toContain('Re-time AI102 to 07:20');
    expect(html).toContain('AI102');
    expect(html).toContain('10 min of turnaround slack');
    expect(html).toContain('Flight delay (min)');
    expect(html).toContain('110');
    expect(html).toContain('Passengers of AI102 depart 110 min late');
    expect(html).toContain('Schedule');
    expect(html).toContain('data-testid="upstream-considered"');
    expect(html).toContain('BOM</span> hop 0: Re-time departure — accepted (not executed) by bom.ops');
    expect(html).toContain('Awaiting decision');
    expect(html).toContain('Executable');
    expect(html).toContain('version 0');
  });

  it('offers Accept and Reject to the airport’s controller only while pending', () => {
    const html = renderToStaticMarkup(<ProposalCard proposal={proposal()} />);
    expect(html).toContain('data-testid="accept"');
    expect(html).toContain('data-testid="reject"');
    const viewer = renderToStaticMarkup(<ProposalCard proposal={proposal({ can_decide: false })} />);
    expect(viewer).not.toContain('data-testid="accept"');
    expect(viewer).toContain('Only operations controllers of BLR can decide this proposal.');
    const decided = renderToStaticMarkup(<ProposalCard proposal={proposal({ status: 'ACCEPTED', decided_by: 'blr.ops' })} />);
    expect(decided).not.toContain('data-testid="accept"');
    expect(decided).toContain('Accepted by blr.ops');
  });

  it('asks for confirmation before accepting and says what accepting does not do', () => {
    const html = renderToStaticMarkup(<ProposalCard proposal={proposal()} initialMode="confirm-accept" />);
    expect(html).toContain('data-testid="confirm-accept"');
    expect(html).toContain('it does not change any flight until it is executed');
    expect(html).toContain('does not approve other airports’ proposals');
    expect(html).toContain('Confirm accept');
  });

  it('requires a reason to reject', () => {
    const html = renderToStaticMarkup(<ProposalCard proposal={proposal()} initialMode="reject" />);
    expect(html).toContain('data-testid="reject-form"');
    expect(html).toContain('Reason (required, kept in the history)');
    expect(validRejectReason('   ')).toContain('Enter why');
    expect(validRejectReason('x'.repeat(1001))).toContain('1000');
    expect(validRejectReason('Slot cannot move')).toBeNull();
  });

  it('marks advisory proposals as not executed by AeroSync and offers Execute only when the backend allows it', () => {
    const advisory = renderToStaticMarkup(<ProposalCard proposal={proposal({ executable: false, action_type: 'PASSENGER_REBOOKING', status: 'ACCEPTED', can_decide: false })} />);
    expect(advisory).toContain('Advisory · not executed by AeroSync');
    expect(advisory).not.toContain('data-testid="execute"');
    const executable = renderToStaticMarkup(<ProposalCard proposal={proposal({ status: 'ACCEPTED', can_execute: true })} />);
    expect(executable).toContain('data-testid="execute"');
    const confirming = renderToStaticMarkup(<ProposalCard proposal={proposal({ status: 'ACCEPTED', can_execute: true })} initialMode="confirm-execute" />);
    expect(confirming).toContain('If a flight changed since the proposal was made, nothing is applied.');
  });

  it('shows success, conflict and failure of a decision', () => {
    const conflict = outcomeFor('accept', null, new ApiError('conflict', 'Proposal 7 was changed by blr.ops2', '/api/proposals/7/accept', 409, 'version_conflict'));
    expect(conflict).toEqual({ kind: 'conflict', title: 'Changed by another operator', detail: 'Proposal 7 was changed by blr.ops2 The latest state has been loaded.' });
    const html = renderToStaticMarkup(<ProposalCard proposal={proposal()} outcome={conflict} />);
    expect(html).toContain('notice--warning');
    expect(html).toContain('Changed by another operator');
    expect(outcomeFor('accept', proposal(), null).detail).toContain('Nothing is changed on the flights until it is executed');
    expect(outcomeFor('accept', proposal({ executable: false }), null).detail).toContain('advisory');
    expect(outcomeFor('reject', proposal(), null).title).toBe('Rejected.');
    expect(outcomeFor('execute', null, new ApiError('server', 'boom', '/x', 500)).kind).toBe('error');
  });
});

describe('connected-flight diagram', () => {
  it('draws every propagated flight at its hop, outlines the user’s flights and shows the depth limit', () => {
    const html = renderToStaticMarkup(<PropagationGraph tree={propagationTree()} highlightAirports={['BLR']} />);
    expect(html).toContain('data-testid="propagation-graph"');
    expect(html).toContain('data-testid="hop-node-AI101" data-hop="0"');
    expect(html).toContain('data-testid="hop-node-AI102" data-hop="1"');
    expect(html).toContain('data-testid="hop-node-AI103" data-hop="2"');
    expect(html).toContain('Hop 3 · not propagated');
    expect(html).toContain('+110 min');
    expect(html).toContain('hop-graph__node--mine');
    expect(html).toContain('BOM: Re-time · accepted');
    expect((html.match(/class="hop-graph__edge"/g) ?? []).length).toBe(2);
    expect(html).toContain('Maximum depth 2');
  });
});

describe('disruption views', () => {
  it('summarizes the disruption with propagation status, depth and the user’s hop', () => {
    const html = renderToStaticMarkup(<SummaryCard disruption={networkDisruption()} />);
    expect(html).toContain('AI101 · Aircraft Fault');
    expect(html).toContain('BOM → BLR');
    expect(html).toContain('120 min');
    expect(html).toContain('bom.ops');
    expect(html).toContain('Complete · max depth 2 · 3 flights');
    expect(html).toContain('Hop 1');
    const failed = renderToStaticMarkup(<SummaryCard disruption={networkDisruption({ propagation_status: 'FAILED', propagation_note: 'Database unavailable' })} />);
    expect(failed).toContain('Propagation failed: Database unavailable');
  });

  it('lists the airports reached with their hop and marks the user’s own', () => {
    const html = renderToStaticMarkup(<AirportsTable disruption={networkDisruption()} />);
    expect(html).toContain('Origin of the disruption');
    expect(html).toContain('Yours');
    expect(html).toContain('1 pending · 0 accepted · 0 rejected · 0 executed');
    expect(html).toContain('Decided by that airport');
  });

  it('shows upstream decisions or says there are none', () => {
    const none = renderToStaticMarkup(<UpstreamList proposals={[]} />);
    expect(none).toContain('data-testid="no-upstream"');
    const some = renderToStaticMarkup(<UpstreamList proposals={[proposal({ airport: 'BOM', hop: 0, status: 'REJECTED', decided_by: 'bom.ops', decision_reason: 'Spare aircraft instead' })]} />);
    expect(some).toContain('Rejected by bom.ops');
    expect(some).toContain('Spare aircraft instead');
  });

  it('lists disruptions with their airports, the selected airport’s hop and what awaits the user', () => {
    const html = renderToStaticMarkup(<DisruptionList rows={[networkDisruption()]} selectedAirport="BLR" onOpen={() => undefined} />);
    expect(html).toContain('AI101');
    expect(html).toContain('Shared · bom.ops');
    expect(html).toContain('BOM·0');
    expect(html).toContain('BLR·1');
    expect(html).toContain('DEL·2');
    expect(html).toContain('1 to decide');
  });

  it('counts active, awaiting, propagated and resolved disruptions', () => {
    const rows = [
      networkDisruption({ id: 1 }),
      networkDisruption({ id: 2, my_hop: 0, pending_for_me: 2 }),
      networkDisruption({ id: 3, status: 'RESOLVED', pending_for_me: 0 }),
      networkDisruption({ id: 4, workflow: 'SINGLE_FLIGHT', my_hop: undefined, pending_for_me: 0, airports: undefined }),
    ];
    expect(disruptionCounts(rows)).toEqual({ active: 3, awaiting: 3, propagated: 1, resolved: 1 });
    expect(dashboardItems(rows).open.map((r) => r.id)).toEqual([4, 2, 1]);
  });

  it('says where a new report went, and when a retried report was already received', () => {
    expect(reportedText(networkDisruption(), true)).toBe('Reported AI101. Reached BLR (hop 1), DEL (hop 2). Each airport decides its own proposals.');
    expect(reportedText(networkDisruption(), false)).toContain('already received');
    expect(reportedText(networkDisruption({ airports: [involved('BOM', 0)] }), true)).toContain('No connected flight is affected.');
  });

  it('shows the dashboard summary with counts and activity', () => {
    const html = renderToStaticMarkup(
      <DashboardDisruptionsView rows={[networkDisruption()]} events={[event(5, 'PROPOSAL_ACCEPTED', { summary: 'BOM accepted re-time of AI101' })]} now={NOW} onOpen={() => undefined} onAll={() => undefined} />,
    );
    expect(html).toContain('1 active · 1 proposal awaiting you · 1 decision recorded');
    expect(html).toContain('BOM accepted re-time of AI101');
    expect(html).toContain('Proposal accepted');
  });

  it('shows the history including rejections and the activity with actors', () => {
    const history = renderToStaticMarkup(<DecisionHistory now={NOW} items={[
      { id: 1, proposal_id: 9, proposal_title: 'Re-time AI103', action_type: 'DELAY_ADJUSTMENT', airport: 'DEL', hop: 2, decision: 'REJECTED', actor: 'del.ops', reason: 'Slot cannot move', proposal_version: 0, created_at: '2026-11-12T17:14:00Z' },
    ]} />);
    expect(history).toContain('Rejected');
    expect(history).toContain('del.ops');
    expect(history).toContain('Slot cannot move');
    const activity = renderToStaticMarkup(<ActivityList now={NOW} events={[event(3, 'DISRUPTION_PROPAGATED', { airport: 'BLR', hop: 1, actor: 'system' })]} />);
    expect(activity).toContain('Propagated');
    expect(activity).toContain('by system');
    expect(activity).toContain('3 min ago');
  });

  it('shows the live connection state', () => {
    expect(renderToStaticMarkup(<LiveIndicator status="live" />)).toContain('live-indicator--live');
    expect(renderToStaticMarkup(<LiveIndicator status="reconnecting" />)).toContain('Reconnecting…');
  });
});

describe('reporting a shared disruption', () => {
  const movement = (id: string, status: FlightMovement['status']): FlightMovement => ({
    node_id: `flight:${id}`, flight_instance_id: id, flight_number: `AI${id}`, operating_airline: 'AI', operating_date: '2026-11-09',
    counterpart_airport: 'BLR', scheduled_time: '2026-11-08T21:30:00Z', scheduled_time_local: '2026-11-09T03:00:00', estimated_time: null,
    actual_time: null, status, delay_minutes: 0, aircraft_registration: null, aircraft_type: null, assigned_gate: null, data_origin: 'SYNTHETIC',
  });

  it('only offers flights that have not left', () => {
    const flights = reportableDepartures([movement('1', 'SCHEDULED'), movement('2', 'DEPARTED'), movement('3', 'DELAYED'), movement('4', 'CANCELLED')]);
    expect(flights.map((f) => f.flight_instance_id)).toEqual(['1', '3']);
  });

  it('validates the form and keeps the idempotency key', () => {
    const base = { flightId: 'f-1', type: 'AIRCRAFT_FAULT' as const, delay: '120', severity: '' as const, description: '  ' };
    expect(buildReport({ ...base, flightId: '' }, 'k')).toBe('Choose a departing flight.');
    expect(buildReport({ ...base, delay: '2' }, 'k')).toContain('5 to 1440');
    expect(buildReport({ ...base, delay: '12.5' }, 'k')).toContain('5 to 1440');
    expect(buildReport(base, 'web-key')).toEqual({ flight_id: 'f-1', type: 'AIRCRAFT_FAULT', delay_minutes: 120, idempotency_key: 'web-key' });
    expect(buildReport({ ...base, severity: 'CRITICAL', description: 'Hydraulics' }, 'k')).toMatchObject({ severity: 'CRITICAL', description: 'Hydraulics' });
  });

  it('sends shared rows of the operations panel to the Disruptions page', () => {
    expect(isShared({ flight_instance_id: 'x', propagation_status: 'COMPLETE' })).toBe(true);
    expect(isShared({ flight_instance_id: 'x', propagation_status: null })).toBe(false);
    expect(isShared({ flight_instance_id: null, propagation_status: null })).toBe(false);
  });
});
