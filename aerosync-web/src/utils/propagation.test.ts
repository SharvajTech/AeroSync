import { describe, expect, it } from 'vitest';
import { LiveEventHub } from '../state/LiveEvents';
import { event, IDS, networkDisruption, proposal, propagationTree } from '../test/networkFixtures';
import {
  withDecisionResults,
  actionLabel,
  changesDisruptionList,
  concernsDisruption,
  decidableAirports,
  flightNumbers,
  impactValue,
  layoutPropagation,
  localImpact,
  myAirports,
  NODE_WIDTH,
  clip,
  shortStatus,
  sortNetworkDisruptions,
  sortProposals,
  upstreamDecisions,
} from './propagation';

describe('connected-flight layout', () => {
  it('puts flights in one column per hop and shows the first hop beyond the maximum depth as not propagated', () => {
    const layout = layoutPropagation(propagationTree());
    expect(layout.columns.map((c) => c.label)).toEqual(['Hop 0 · origin', 'Hop 1', 'Hop 2', 'Hop 3 · not propagated']);
    expect(layout.columns.map((c) => c.beyondLimit)).toEqual([false, false, false, true]);
    const x = Object.fromEntries(layout.nodes.map((n) => [n.flight.flight_number, n.x]));
    expect(x.AI101).toBeLessThan(x.AI102);
    expect(x.AI102).toBeLessThan(x.AI103);
    expect(layout.width).toBeGreaterThan(x.AI103 + NODE_WIDTH);
  });

  it('draws one directed edge per dependency from the delayed flight to the dependent one', () => {
    const layout = layoutPropagation(propagationTree());
    expect(layout.edges.map((e) => `${e.from.flight.flight_number}->${e.to.flight.flight_number}`)).toEqual(['AI101->AI102', 'AI102->AI103']);
    layout.edges.forEach((e) => {
      expect(e.path.startsWith(`M ${e.from.x + NODE_WIDTH} `)).toBe(true);
      expect(e.path.endsWith(`${e.to.x} ${e.to.y + layout.nodeHeight / 2}`)).toBe(true);
    });
  });

  it('ignores edges to flights that are not in the tree', () => {
    const tree = propagationTree();
    tree.edges.push({ dependency_id: 'x', source_flight_id: IDS.ai103, target_flight_id: 'not-propagated', type: 'AIRCRAFT_ROTATION', impact_weight: 1 });
    expect(layoutPropagation(tree).edges).toHaveLength(2);
  });
});

describe('airport view of a shared disruption', () => {
  it('knows the user’s airports and where they may decide', () => {
    const d = networkDisruption();
    expect(myAirports(d).map((a) => a.airport)).toEqual(['BLR']);
    expect(decidableAirports(d)).toEqual(['BLR']);
    expect(decidableAirports(networkDisruption({ airports: [] }))).toEqual([]);
  });

  it('lists upstream decisions of other airports, never their pending proposals', () => {
    const list = [
      proposal({ id: 1, airport: 'BOM', hop: 0, status: 'ACCEPTED' }),
      proposal({ id: 2, airport: 'BOM', hop: 0, status: 'PENDING' }),
      proposal({ id: 3, airport: 'BLR', hop: 1, status: 'PENDING' }),
      proposal({ id: 4, airport: 'BOM', hop: 0, status: 'REJECTED' }),
    ];
    expect(upstreamDecisions(list, ['BLR']).map((p) => p.id)).toEqual([1, 4]);
  });

  it('orders proposals: open first, superseded last, newest first', () => {
    const list = [
      proposal({ id: 1, status: 'SUPERSEDED' }),
      proposal({ id: 2, status: 'PENDING' }),
      proposal({ id: 3, status: 'REJECTED' }),
      proposal({ id: 4, status: 'PENDING' }),
      proposal({ id: 5, status: 'ACCEPTED' }),
    ];
    expect(sortProposals(list).map((p) => p.id)).toEqual([4, 2, 5, 3, 1]);
  });

  it('finds the departures and arrivals of an airport and names flights by number', () => {
    const tree = propagationTree();
    const blr = localImpact(tree, 'BLR');
    expect(blr.departures.map((f) => f.flight_number)).toEqual(['AI102']);
    expect(blr.arrivals.map((f) => f.flight_number)).toEqual(['AI101']);
    expect(flightNumbers([IDS.ai102, 'abcdef0123456789'], tree)).toEqual(['AI102', '1 other flight (see the title)']);
    expect(flightNumbers([IDS.ai101, IDS.ai102], tree)).toEqual(['AI101', 'AI102']);
  });

  it('formats impact values and action names', () => {
    expect(impactValue(true)).toBe('Yes');
    expect(impactValue(null)).toBe('—');
    expect(impactValue('2026-11-09T01:50:00Z')).toContain('07:20');
    expect(impactValue(110)).toBe('110');
    expect(actionLabel('AIRCRAFT_SWAP')).toBe('Aircraft swap');
    expect(actionLabel('SOMETHING_NEW')).toBe('Something New');
    expect(clip('BOM: Re-time departure · accepted', 12)).toBe('BOM: Re-tim…');
    expect(clip('short', 12)).toBe('short');
    expect(shortStatus('EXECUTED')).toBe('executed');
  });

  it('sorts open disruptions before resolved ones', () => {
    const rows = [networkDisruption({ id: 1, status: 'RESOLVED' }), networkDisruption({ id: 2 }), networkDisruption({ id: 3 })];
    expect(sortNetworkDisruptions(rows).map((r) => r.id)).toEqual([3, 2, 1]);
  });
});

describe('live events', () => {
  it('matches events to the views they change', () => {
    expect(concernsDisruption(event(1, 'PROPOSAL_ACCEPTED'), 42)).toBe(true);
    expect(concernsDisruption(event(1, 'PROPOSAL_ACCEPTED', { disruption_id: 7 }), 42)).toBe(false);
    expect(changesDisruptionList(event(1, 'DISRUPTION_PROPAGATED'))).toBe(true);
    expect(changesDisruptionList(event(1, 'X', { disruption_id: null }))).toBe(false);
  });

  it('hands every event to the session’s listeners and keeps the latest ones', () => {
    const hub = new LiveEventHub();
    const seen: number[] = [];
    const off = hub.onEvent((e) => seen.push(e.id));
    let resyncs = 0;
    hub.onResync(() => { resyncs += 1; });
    for (let id = 1; id <= 25; id += 1) hub.emit(event(id, 'PROPOSAL_ACCEPTED'));
    off();
    hub.emit(event(26, 'PROPOSAL_ACCEPTED'));
    hub.resync('reconnected');
    expect(seen).toHaveLength(25);
    expect(hub.recent).toHaveLength(20);
    expect(hub.recent[0].id).toBe(26);
    expect(resyncs).toBe(1);
    let statusChanges = 0;
    hub.onStatus(() => { statusChanges += 1; });
    hub.setStatus('live');
    expect(hub.status).toBe('live');
    expect(statusChanges).toBe(1);
  });
});

describe('proposal versions after a decision', () => {
  it('keeps the newer of the loaded and the returned copy of each proposal', () => {
    const a = proposal({ id: 1, version: 3, status: 'PENDING' });
    const b = proposal({ id: 2, version: 0, status: 'PENDING' });
    const acceptedA = proposal({ id: 1, version: 4, status: 'ACCEPTED' });
    expect(withDecisionResults([a, b], { 1: acceptedA })).toEqual([acceptedA, b]);
  });

  it('lets a reload that is newer than the decision answer win', () => {
    const acceptedA = proposal({ id: 1, version: 4, status: 'ACCEPTED' });
    const executedA = proposal({ id: 1, version: 6, status: 'EXECUTED' });
    expect(withDecisionResults([executedA], { 1: acceptedA })).toEqual([executedA]);
  });

  it('never adds a proposal the reload no longer lists', () => {
    expect(withDecisionResults([], { 1: proposal({ id: 1, version: 4 }) })).toEqual([]);
  });
});
