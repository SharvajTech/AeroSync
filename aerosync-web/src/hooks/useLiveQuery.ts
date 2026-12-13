import { useCallback, useEffect, useRef, useState } from 'react';

export interface LiveQuery<T> {
  data: T | undefined;
  /** Error of the latest load; `data` is then the last good answer (if any). */
  error: unknown;
  /** First load of this key. */
  loading: boolean;
  /** Reloading while showing the previous answer. */
  refreshing: boolean;
  reload: () => void;
}

interface State<T> {
  key: string | null;
  data: T | undefined;
  error: unknown;
  loading: boolean;
  refreshing: boolean;
}

/**
 * Loads data that other operators change (not cached). `refresh` (for
 * example from {@link useLiveRefresh}) reloads it while the previous answer
 * stays on screen; answers of superseded loads are ignored.
 */
export function useLiveQuery<T>(key: string | null, load: () => Promise<T>, refresh = 0): LiveQuery<T> {
  const loadRef = useRef(load);
  loadRef.current = load;
  const [nonce, setNonce] = useState(0);
  const sequence = useRef(0);
  const [state, setState] = useState<State<T>>({ key, data: undefined, error: undefined, loading: key !== null, refreshing: false });

  useEffect(() => {
    const request = ++sequence.current;
    if (key === null) {
      setState({ key, data: undefined, error: undefined, loading: false, refreshing: false });
      return;
    }
    setState((previous) => previous.key === key
      ? { ...previous, refreshing: previous.data !== undefined, loading: previous.data === undefined }
      : { key, data: undefined, error: undefined, loading: true, refreshing: false });
    loadRef.current().then(
      (data) => {
        if (request === sequence.current) setState({ key, data, error: undefined, loading: false, refreshing: false });
      },
      (error: unknown) => {
        if (request === sequence.current) {
          setState((previous) => ({
            key,
            data: previous.key === key ? previous.data : undefined,
            error,
            loading: false,
            refreshing: false,
          }));
        }
      },
    );
  }, [key, refresh, nonce]);

  const reload = useCallback(() => setNonce((n) => n + 1), []);
  const fresh = state.key === key;
  return {
    data: fresh ? state.data : undefined,
    error: fresh ? state.error : undefined,
    loading: fresh ? state.loading : key !== null,
    refreshing: fresh && state.refreshing,
    reload,
  };
}
