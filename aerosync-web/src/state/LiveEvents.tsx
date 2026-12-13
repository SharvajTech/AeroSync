import { createContext, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { apiBaseUrl } from '../api/config';
import { currentToken, reportUnauthorized } from '../api/client';
import type { OperationalEvent } from '../api/types';
import { EventStream, type ResyncReason, type StreamStatus } from '../realtime/eventStream';

type EventListener = (event: OperationalEvent) => void;
type ResyncListener = (reason: ResyncReason) => void;

/** Listeners of one signed-in session; also usable without React (tests). */
export class LiveEventHub {
  private readonly eventListeners = new Set<EventListener>();
  private readonly resyncListeners = new Set<ResyncListener>();
  private readonly statusListeners = new Set<() => void>();
  status: StreamStatus = 'connecting';
  detail: string | null = null;
  /** The most recent events, newest first (for the activity ticker). */
  recent: OperationalEvent[] = [];

  emit = (event: OperationalEvent): void => {
    this.recent = [event, ...this.recent].slice(0, 20);
    this.eventListeners.forEach((listener) => listener(event));
  };

  resync = (reason: ResyncReason): void => {
    this.resyncListeners.forEach((listener) => listener(reason));
  };

  setStatus = (status: StreamStatus, detail?: string): void => {
    this.status = status;
    this.detail = detail ?? null;
    this.statusListeners.forEach((listener) => listener());
  };

  onEvent(listener: EventListener): () => void {
    this.eventListeners.add(listener);
    return () => this.eventListeners.delete(listener);
  }

  onResync(listener: ResyncListener): () => void {
    this.resyncListeners.add(listener);
    return () => this.resyncListeners.delete(listener);
  }

  onStatus(listener: () => void): () => void {
    this.statusListeners.add(listener);
    return () => this.statusListeners.delete(listener);
  }
}

const LiveEventsContext = createContext<LiveEventHub | null>(null);

/**
 * One event stream per signed-in session (remounted per user). Pages listen
 * for the events that concern what they show and read the persisted state
 * again; nothing is changed from the event payload alone.
 */
export function LiveEventsProvider({ children, hub: providedHub, connect = true }: {
  children: ReactNode;
  hub?: LiveEventHub;
  /** False in tests and static renders: no connection is opened. */
  connect?: boolean;
}) {
  const hub = useMemo(() => providedHub ?? new LiveEventHub(), [providedHub]);
  useEffect(() => {
    if (!connect) return undefined;
    const stream = new EventStream({
      url: `${apiBaseUrl()}/api/events/stream`,
      token: currentToken,
      onEvent: hub.emit,
      onResync: hub.resync,
      onStatus: hub.setStatus,
      onUnauthorized: reportUnauthorized,
    });
    stream.start();
    return () => stream.stop();
  }, [hub, connect]);
  return <LiveEventsContext.Provider value={hub}>{children}</LiveEventsContext.Provider>;
}

/** The hub of the current session; a detached one outside a provider (nothing is received). */
export function useLiveHub(): LiveEventHub {
  const hub = useContext(LiveEventsContext);
  const fallback = useRef<LiveEventHub | null>(null);
  if (hub) return hub;
  if (!fallback.current) fallback.current = new LiveEventHub();
  return fallback.current;
}

/** Connection status of the event stream, re-rendering when it changes. */
export function useLiveStatus(): { status: StreamStatus; detail: string | null } {
  const hub = useLiveHub();
  const [, setTick] = useState(0);
  useEffect(() => hub.onStatus(() => setTick((n) => n + 1)), [hub]);
  return { status: hub.status, detail: hub.detail };
}

/** Delay that groups the bursts of events one change produces (propagation, refresh of several airports). */
export const REFRESH_DEBOUNCE_MS = 400;

/**
 * A counter that increases when an event matching `filter` arrives, or when
 * events may have been missed (reconnect). Put it in the dependencies of a
 * load so the view reads the backend again.
 */
export function useLiveRefresh(filter: (event: OperationalEvent) => boolean, deps: readonly unknown[] = []): {
  token: number;
  last: OperationalEvent | null;
} {
  const hub = useLiveHub();
  const [state, setState] = useState<{ token: number; last: OperationalEvent | null }>({ token: 0, last: null });
  const filterRef = useRef(filter);
  filterRef.current = filter;
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | null = null;
    let last: OperationalEvent | null = null;
    const bump = () => {
      if (timer !== null) return;
      timer = setTimeout(() => {
        timer = null;
        setState((previous) => ({ token: previous.token + 1, last }));
      }, REFRESH_DEBOUNCE_MS);
    };
    const offEvent = hub.onEvent((event) => {
      if (!filterRef.current(event)) return;
      last = event;
      bump();
    });
    const offResync = hub.onResync(() => bump());
    return () => {
      offEvent();
      offResync();
      if (timer !== null) clearTimeout(timer);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [hub, ...deps]);
  return state;
}
