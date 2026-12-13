import { describe, expect, it } from 'vitest';
import type { OperationalEvent } from '../api/types';
import { EventStream, type StreamStatus } from './eventStream';
import { SseParser } from './sse';

describe('SSE parser', () => {
  it('assembles messages split across chunks and lines', () => {
    const parser = new SseParser();
    expect(parser.push('id: 5\nevent: operational-event\nda')).toEqual([]);
    expect(parser.push('ta: {"id":5,\ndata: "type":"X"}\n')).toEqual([]);
    expect(parser.push('\n')).toEqual([{ id: '5', event: 'operational-event', data: '{"id":5,\n"type":"X"}' }]);
  });

  it('handles CRLF, comments, default event names and empty data', () => {
    const parser = new SseParser();
    const messages = parser.push(':keepalive\r\n\r\nevent:ready\r\ndata:{}\r\n\r\ndata: hello\n\n');
    expect(messages).toEqual([
      { id: null, event: 'ready', data: '{}' },
      { id: null, event: 'message', data: 'hello' },
    ]);
  });

  it('waits when a chunk ends between CR and LF', () => {
    const parser = new SseParser();
    expect(parser.push('data: a\r')).toEqual([]);
    expect(parser.push('\n\r\n')).toEqual([{ id: null, event: 'message', data: 'a' }]);
  });
});

// ── a scripted backend ────────────────────────────────────────────────────

interface Call {
  url: string;
  headers: Record<string, string>;
}

type Script = { status: number; frames?: string[]; body?: string; keepOpen?: boolean } | 'network-error';

function sse(event: string, data: unknown, id?: number): string {
  return `${id !== undefined ? `id:${id}\n` : ''}event:${event}\ndata:${JSON.stringify(data)}\n\n`;
}

function operational(id: number, type = 'PROPOSAL_ACCEPTED'): string {
  return sse('operational-event', { id, type, disruption_id: 9, summary: `${type} ${id}`, created_at: '2026-11-12T10:00:00Z' }, id);
}

function harness(scripts: Script[]) {
  const calls: Call[] = [];
  const timers: { callback: () => void; ms: number }[] = [];
  const events: OperationalEvent[] = [];
  const statuses: StreamStatus[] = [];
  const resyncs: string[] = [];
  const unauthorized: number[] = [];
  let index = 0;
  const fetchImpl = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), headers: { ...(init?.headers as Record<string, string>) } });
    const script = scripts[Math.min(index, scripts.length - 1)];
    index += 1;
    if (script === 'network-error') throw new TypeError('Failed to fetch');
    if (script.status !== 200) {
      return new Response(script.body ?? JSON.stringify({ error: 'nope', code: 'forbidden' }), { status: script.status });
    }
    const encoder = new TextEncoder();
    const frames = script.frames ?? [];
    const signal = init?.signal;
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        frames.forEach((frame) => controller.enqueue(encoder.encode(frame)));
        if (!script.keepOpen) controller.close();
        else signal?.addEventListener('abort', () => controller.error(new DOMException('aborted', 'AbortError')));
      },
    });
    return new Response(body, { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
  }) as typeof fetch;
  const stream = new EventStream({
    url: '/api/events/stream',
    token: () => 'token-abc',
    onEvent: (e) => events.push(e),
    onStatus: (s) => statuses.push(s),
    onResync: (r) => resyncs.push(r),
    onUnauthorized: (e) => unauthorized.push(e.status ?? 0),
    fetchImpl,
    setTimer: (callback, ms) => {
      timers.push({ callback, ms });
      return timers.length;
    },
    clearTimer: () => undefined,
    random: () => 1,
  });
  return { stream, calls, timers, events, statuses, resyncs, unauthorized };
}

const settle = () => new Promise((resolve) => setTimeout(resolve, 0));
async function settleAll() {
  for (let i = 0; i < 10; i += 1) await settle();
}

describe('event stream client', () => {
  it('sends the token in the header (not the URL), goes live on ready and delivers each event once', async () => {
    const h = harness([{ status: 200, keepOpen: true, frames: [sse('ready', { last_event_id: 0 }), operational(3), operational(3), operational(2), operational(4)] }]);
    h.stream.start();
    await settleAll();
    expect(h.calls).toHaveLength(1);
    expect(h.calls[0].url).toBe('/api/events/stream');
    expect(h.calls[0].url).not.toContain('token');
    expect(h.calls[0].headers.Authorization).toBe('Bearer token-abc');
    expect(h.calls[0].headers.Accept).toBe('text/event-stream');
    expect(h.calls[0].headers['Last-Event-ID']).toBeUndefined();
    expect(h.statuses).toEqual(['connecting', 'live']);
    expect(h.events.map((e) => e.id)).toEqual([3, 4]);
    expect(h.stream.lastEventId).toBe(4);
    h.stream.stop();
    expect(h.statuses.at(-1)).toBe('stopped');
  });

  it('reconnects after the stream closes, resumes with Last-Event-ID and asks the app to re-read the state', async () => {
    const h = harness([
      { status: 200, frames: [sse('ready', {}), operational(10)] },
      { status: 200, keepOpen: true, frames: [sse('ready', {}), operational(10), operational(11)] },
    ]);
    h.stream.start();
    await settleAll();
    expect(h.statuses.at(-1)).toBe('reconnecting');
    expect(h.timers).toHaveLength(1);
    expect(h.timers[0].ms).toBe(1000);
    h.timers[0].callback();
    await settleAll();
    expect(h.calls[1].headers['Last-Event-ID']).toBe('10');
    expect(h.events.map((e) => e.id)).toEqual([10, 11]);
    expect(h.resyncs).toEqual(['reconnected']);
    expect(h.statuses.at(-1)).toBe('live');
    h.stream.stop();
  });

  it('backs off exponentially while the backend is unreachable, up to a limit', async () => {
    const h = harness(['network-error']);
    h.stream.start();
    await settleAll();
    for (let i = 0; i < 6; i += 1) {
      h.timers[i].callback();
      await settleAll();
    }
    expect(h.timers.map((t) => t.ms)).toEqual([1000, 2000, 4000, 8000, 16000, 30000, 30000]);
    expect(h.statuses.at(-1)).toBe('reconnecting');
    expect(EventStream.backoff(3, 1000, 30_000, () => 0)).toBe(4000);
    h.stream.stop();
  });

  it('ends the session on 401 and stops on 403 without retrying', async () => {
    const unauthorized = harness([{ status: 401, body: JSON.stringify({ error: 'Token expired', code: 'token_expired' }) }]);
    unauthorized.stream.start();
    await settleAll();
    expect(unauthorized.unauthorized).toEqual([401]);
    expect(unauthorized.timers).toHaveLength(0);
    expect(unauthorized.statuses.at(-1)).toBe('stopped');

    const forbidden = harness([{ status: 403 }]);
    forbidden.stream.start();
    await settleAll();
    expect(forbidden.statuses.at(-1)).toBe('forbidden');
    expect(forbidden.timers).toHaveLength(0);
    expect(forbidden.unauthorized).toEqual([]);
  });

  it('retries on server errors and passes a server resync request on', async () => {
    const h = harness([{ status: 503 }, { status: 200, keepOpen: true, frames: [sse('resync', { reason: 'too many' }), sse('ready', {})] }]);
    h.stream.start();
    await settleAll();
    expect(h.timers).toHaveLength(1);
    h.timers[0].callback();
    await settleAll();
    expect(h.resyncs).toEqual(['server']);
    expect(h.statuses.at(-1)).toBe('live');
    h.stream.stop();
  });

  it('does not reconnect after stop', async () => {
    const h = harness([{ status: 200, frames: [sse('ready', {})] }]);
    h.stream.start();
    h.stream.stop();
    await settleAll();
    expect(h.timers).toHaveLength(0);
    expect(h.events).toHaveLength(0);
  });
});
