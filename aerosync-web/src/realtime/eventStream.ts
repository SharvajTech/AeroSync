import { ApiError, errorBody, kindForStatus } from '../api/client';
import type { OperationalEvent } from '../api/types';
import { SseParser } from './sse';

/**
 * connecting: first connection; live: subscribed and receiving; reconnecting:
 * lost, retrying with back-off; forbidden: the backend refused the
 * subscription (403); stopped: signed out or stopped by the app.
 */
export type StreamStatus = 'connecting' | 'live' | 'reconnecting' | 'forbidden' | 'stopped';

/** Why the persisted state should be read again. */
export type ResyncReason = 'reconnected' | 'server';

export interface EventStreamOptions {
  /** Absolute or relative URL of GET /api/events/stream. */
  url: string;
  /** Current session token, read on every (re)connect. */
  token: () => string | null;
  onEvent: (event: OperationalEvent) => void;
  onStatus?: (status: StreamStatus, detail?: string) => void;
  /**
   * Events may have been missed (reconnected after a gap, or the server asks
   * for it): the app reads the persisted state again. PostgreSQL stays the
   * source of truth; the stream only says when to look.
   */
  onResync?: (reason: ResyncReason) => void;
  /** 401: the session ended. */
  onUnauthorized?: (error: ApiError) => void;
  fetchImpl?: typeof fetch;
  setTimer?: (callback: () => void, ms: number) => unknown;
  clearTimer?: (handle: unknown) => void;
  random?: () => number;
  minDelayMs?: number;
  maxDelayMs?: number;
}

/** Name of the operational events on the stream (other names are control messages). */
export const EVENT_NAME = 'operational-event';
const SEEN_LIMIT = 1000;

/**
 * Real-time operational events over Server-Sent Events, read with fetch so
 * the token travels in the Authorization header (never in the URL).
 * Reconnects with exponential back-off and resumes with Last-Event-ID; events
 * are delivered at most once (ids are unique and increasing).
 */
export class EventStream {
  private readonly options: EventStreamOptions;
  private controller: AbortController | null = null;
  private timer: unknown = null;
  private attempts = 0;
  private running = false;
  private everLive = false;
  private status: StreamStatus = 'stopped';
  private readonly seen = new Set<number>();
  private seenOrder: number[] = [];
  /** Last event id processed; sent as Last-Event-ID on reconnect. */
  lastEventId: number | null = null;

  constructor(options: EventStreamOptions) {
    this.options = options;
  }

  start(): void {
    if (this.running) return;
    this.running = true;
    this.attempts = 0;
    void this.connect();
  }

  stop(): void {
    this.running = false;
    this.cancelTimer();
    this.controller?.abort();
    this.controller = null;
    this.setStatus('stopped');
  }

  get currentStatus(): StreamStatus {
    return this.status;
  }

  /** Delay before reconnect attempt `attempt` (0-based): 1 s, 2 s, 4 s ... capped, with jitter. */
  static backoff(attempt: number, minMs = 1000, maxMs = 30_000, random: () => number = Math.random): number {
    const base = Math.min(maxMs, minMs * 2 ** Math.min(attempt, 20));
    return Math.round(base * (0.5 + random() / 2));
  }

  private async connect(): Promise<void> {
    if (!this.running) return;
    this.setStatus(this.everLive ? 'reconnecting' : 'connecting');
    const token = this.options.token();
    if (!token) {
      this.stop();
      return;
    }
    const headers: Record<string, string> = {
      Accept: 'text/event-stream',
      Authorization: `Bearer ${token}`,
    };
    if (this.lastEventId !== null) headers['Last-Event-ID'] = String(this.lastEventId);
    const controller = new AbortController();
    this.controller = controller;
    const fetchImpl = this.options.fetchImpl ?? globalThis.fetch.bind(globalThis);

    let response: Response;
    try {
      response = await fetchImpl(this.options.url, { method: 'GET', headers, signal: controller.signal, cache: 'no-store' });
    } catch {
      this.retry();
      return;
    }
    if (!this.running || controller.signal.aborted) return;

    if (!response.ok) {
      const { message, code } = await errorBody(response);
      const error = new ApiError(kindForStatus(response.status), message, this.options.url, response.status, code);
      if (response.status === 401) {
        this.running = false;
        this.setStatus('stopped', message);
        this.options.onUnauthorized?.(error);
        return;
      }
      if (response.status === 403) {
        this.running = false;
        this.setStatus('forbidden', message);
        return;
      }
      this.retry();
      return;
    }
    if (!response.body) {
      this.retry();
      return;
    }

    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    const parser = new SseParser();
    try {
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        for (const message of parser.push(decoder.decode(value, { stream: true }))) {
          this.handle(message.event, message.id, message.data);
        }
      }
    } catch {
      // network error or aborted: handled below
    }
    if (this.controller === controller) this.controller = null;
    // The server closes the stream after a while (the token is checked again on reconnect).
    if (this.running && !controller.signal.aborted) this.retry();
  }

  private handle(event: string, id: string | null, data: string): void {
    if (event === 'ready') {
      const reconnected = this.everLive;
      this.everLive = true;
      this.attempts = 0;
      this.setStatus('live');
      if (reconnected) this.options.onResync?.('reconnected');
      return;
    }
    if (event === 'resync') {
      this.options.onResync?.('server');
      return;
    }
    if (event !== EVENT_NAME) return;
    let parsed: OperationalEvent;
    try {
      parsed = JSON.parse(data) as OperationalEvent;
    } catch {
      return;
    }
    const eventId = Number(parsed.id ?? id);
    if (!Number.isFinite(eventId)) return;
    if (this.seen.has(eventId) || (this.lastEventId !== null && eventId <= this.lastEventId)) return;
    this.remember(eventId);
    this.lastEventId = eventId;
    this.options.onEvent({ ...parsed, id: eventId });
  }

  private remember(id: number): void {
    this.seen.add(id);
    this.seenOrder.push(id);
    if (this.seenOrder.length > SEEN_LIMIT) {
      const drop = this.seenOrder.splice(0, this.seenOrder.length - SEEN_LIMIT);
      drop.forEach((old) => this.seen.delete(old));
    }
  }

  private retry(): void {
    if (!this.running) return;
    this.setStatus('reconnecting');
    const delay = EventStream.backoff(this.attempts, this.options.minDelayMs, this.options.maxDelayMs, this.options.random);
    this.attempts += 1;
    this.cancelTimer();
    const setTimer = this.options.setTimer ?? ((callback: () => void, ms: number) => setTimeout(callback, ms));
    this.timer = setTimer(() => {
      this.timer = null;
      void this.connect();
    }, delay);
  }

  private cancelTimer(): void {
    if (this.timer === null) return;
    const clearTimer = this.options.clearTimer ?? ((handle: unknown) => clearTimeout(handle as ReturnType<typeof setTimeout>));
    clearTimer(this.timer);
    this.timer = null;
  }

  private setStatus(status: StreamStatus, detail?: string): void {
    if (this.status === status && detail === undefined) return;
    this.status = status;
    this.options.onStatus?.(status, detail);
  }
}
