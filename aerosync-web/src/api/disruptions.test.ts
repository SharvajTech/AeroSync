import { describe, expect, it } from 'vitest';
import { ApiError, configureAuth, conflictTitle, describeError } from './client';
import { decisionBody, disruptionApi, newIdempotencyKey } from './disruptions';
import { networkDisruption, proposal } from '../test/networkFixtures';
import { withDecisionResults } from '../utils/propagation';

interface Seen {
  method: string;
  url: string;
  body: unknown;
  authorization: string | undefined;
}

async function withFetch<T>(reply: (url: string, method: string) => { status: number; body: unknown }, run: (seen: Seen[]) => Promise<T>): Promise<T> {
  const original = globalThis.fetch;
  const seen: Seen[] = [];
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? 'GET';
    seen.push({
      method,
      url,
      body: init?.body ? JSON.parse(String(init.body)) : undefined,
      authorization: (init?.headers as Record<string, string> | undefined)?.Authorization,
    });
    const { status, body } = reply(url, method);
    return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
  }) as typeof fetch;
  configureAuth({ token: () => 'session-token', onUnauthorized: () => undefined });
  try {
    return await run(seen);
  } finally {
    globalThis.fetch = original;
    configureAuth({ token: () => null, onUnauthorized: () => undefined });
  }
}

describe('shared disruption endpoints', () => {
  it('reads summaries, detail, propagation, proposals, history and activity with the session token', async () => {
    await withFetch(() => ({ status: 200, body: [] }), async (seen) => {
      await disruptionApi.list('BLR');
      await disruptionApi.get(42);
      await disruptionApi.propagation(42);
      await disruptionApi.proposals(42);
      await disruptionApi.proposals(42, 'BLR');
      await disruptionApi.history(42, 1, 10);
      await disruptionApi.disruptionActivity(42);
      await disruptionApi.activity('BLR', 0, 5);
      await disruptionApi.myProposals();
      expect(seen.map((s) => `${s.method} ${s.url}`)).toEqual([
        'GET /api/disruptions?view=summary&airport=BLR',
        'GET /api/disruptions/42',
        'GET /api/disruptions/42/propagation',
        'GET /api/disruptions/42/proposals',
        'GET /api/disruptions/42/proposals?airport=BLR',
        'GET /api/disruptions/42/history?page=1&size=10',
        'GET /api/disruptions/42/activity?page=0&size=25',
        'GET /api/activity?airport=BLR&page=0&size=5',
        'GET /api/proposals?status=PENDING',
      ]);
      expect(seen.every((s) => s.authorization === 'Bearer session-token')).toBe(true);
    });
  });

  it('sends the proposal version with every decision and the reason with a rejection', async () => {
    await withFetch(() => ({ status: 200, body: proposal() }), async (seen) => {
      const p = proposal({ id: 7, version: 3 });
      await disruptionApi.accept(p, '  ');
      await disruptionApi.accept(p, 'Hold for the fault');
      await disruptionApi.reject(p, ' Slot cannot move ');
      await disruptionApi.execute(p);
      expect(seen.map((s) => [s.method, s.url, s.body])).toEqual([
        ['POST', '/api/proposals/7/accept', { version: 3 }],
        ['POST', '/api/proposals/7/accept', { version: 3, reason: 'Hold for the fault' }],
        ['POST', '/api/proposals/7/reject', { version: 3, reason: 'Slot cannot move' }],
        ['POST', '/api/proposals/7/execute', { version: 3 }],
      ]);
    });
    expect(decisionBody(0)).toEqual({ version: 0 });
  });

  it('decides with the version the backend returned last, not the one first loaded', async () => {
    const loaded = proposal({ id: 7, version: 3, status: 'PENDING', can_decide: true, can_execute: false });
    const acceptedAnswer = proposal({ id: 7, version: 4, status: 'ACCEPTED', can_decide: false, can_execute: true });
    await withFetch((url) => ({ status: 200, body: url.endsWith('/accept') ? acceptedAnswer : proposal({ id: 7, version: 5, status: 'EXECUTED' }) }), async (seen) => {
      const answer = await disruptionApi.accept(loaded);
      // A reload that started before the decision still carries version 3: it must not win.
      const [shown] = withDecisionResults([loaded], { [answer.id]: answer });
      expect(shown.version).toBe(4);
      expect(shown.can_execute).toBe(true);
      await disruptionApi.execute(shown);
      expect(seen.map((s) => [s.url, s.body])).toEqual([
        ['/api/proposals/7/accept', { version: 3 }],
        ['/api/proposals/7/execute', { version: 4 }],
      ]);
    });
  });

  it('rejects with the version returned by an earlier answer', async () => {
    const loaded = proposal({ id: 9, version: 0 });
    const regenerated = proposal({ id: 9, version: 2 });
    await withFetch(() => ({ status: 200, body: proposal({ id: 9, version: 3, status: 'REJECTED' }) }), async (seen) => {
      const [shown] = withDecisionResults([loaded], { 9: regenerated });
      await disruptionApi.reject(shown, 'Slot cannot move');
      expect(seen[0].body).toEqual({ version: 2, reason: 'Slot cannot move' });
    });
  });

  it('reports with an idempotency key and regenerates one airport', async () => {
    await withFetch((url) => ({ status: url.endsWith('/api/disruptions') ? 201 : 200, body: url.endsWith('/api/disruptions') ? networkDisruption() : [] }), async (seen) => {
      const key = newIdempotencyKey(() => 'fixed');
      expect(key).toBe('web-fixed');
      const created = await disruptionApi.report({ flight_id: 'f-1', type: 'AIRCRAFT_FAULT', delay_minutes: 120, idempotency_key: key });
      expect(created.id).toBe(42);
      await disruptionApi.generate(42, 'BLR');
      await disruptionApi.resolve(42, 'done');
      expect(seen[0]).toMatchObject({ method: 'POST', url: '/api/disruptions', body: { flight_id: 'f-1', idempotency_key: 'web-fixed', delay_minutes: 120 } });
      expect(seen[1]).toMatchObject({ method: 'POST', url: '/api/disruptions/42/proposals/generate?airport=BLR' });
      expect(seen[2]).toMatchObject({ method: 'POST', url: '/api/disruptions/42/resolve', body: { reason: 'done' } });
    });
    expect(newIdempotencyKey().length).toBeLessThanOrEqual(80);
  });

  it('turns a 409 into a conflict with the backend code and a readable headline', async () => {
    await withFetch(() => ({ status: 409, body: { error: 'Proposal 7 was changed by blr.ops2', status: 409, code: 'version_conflict' } }), async () => {
      let caught: unknown;
      try {
        await disruptionApi.accept(proposal(), undefined);
      } catch (error) {
        caught = error;
      }
      expect(caught).toBeInstanceOf(ApiError);
      const error = caught as ApiError;
      expect(error.kind).toBe('conflict');
      expect(error.code).toBe('version_conflict');
      expect(describeError(error)).toEqual({ title: 'Changed by another operator', detail: 'Proposal 7 was changed by blr.ops2' });
    });
    expect(conflictTitle('stale_proposal')).toBe('Proposal out of date');
    expect(conflictTitle('invalid_state')).toBe('Already decided');
    expect(conflictTitle(null)).toBe('Conflict');
  });

  it('reports 403 and 404 as not authorized / not found (the backend decides visibility)', async () => {
    await withFetch((url) => ({ status: url.includes('/43') ? 404 : 403, body: { error: 'Not authorized for airport BOM', status: 403 } }), async () => {
      await expect(disruptionApi.get(43)).rejects.toMatchObject({ kind: 'not_found' });
      await expect(disruptionApi.accept(proposal({ airport: 'BOM' }))).rejects.toMatchObject({ kind: 'forbidden' });
    });
  });
});
