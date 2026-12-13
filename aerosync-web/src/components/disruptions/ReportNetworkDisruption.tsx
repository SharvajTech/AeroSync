import { useMemo, useState, type FormEvent } from 'react';
import { newIdempotencyKey } from '../../api/disruptions';
import {
  DISRUPTION_TYPES,
  type DisruptionSeverity,
  type DisruptionType,
  type FlightMovement,
  type ReportNetworkDisruptionRequest,
} from '../../api/types';
import { localClock, titleCase } from '../../utils/format';

const SEVERITIES: DisruptionSeverity[] = ['LOW', 'MEDIUM', 'HIGH', 'CRITICAL'];
const OPEN_STATUSES = new Set(['SCHEDULED', 'DELAYED', 'BOARDING']);

/** Departures a disruption can still be reported for (not departed, arrived or cancelled). */
export function reportableDepartures(departures: FlightMovement[]): FlightMovement[] {
  return departures.filter((m) => OPEN_STATUSES.has(m.status));
}

/** Validates the form; returns the request or an error message. */
export function buildReport(form: {
  flightId: string;
  type: DisruptionType;
  delay: string;
  severity: '' | DisruptionSeverity;
  description: string;
}, idempotencyKey: string): ReportNetworkDisruptionRequest | string {
  if (!form.flightId) return 'Choose a departing flight.';
  const minutes = Number(form.delay);
  if (!Number.isInteger(minutes) || minutes < 5 || minutes > 1440) return 'Expected delay must be 5 to 1440 minutes.';
  const description = form.description.trim();
  if (description.length > 255) return 'Description: at most 255 characters.';
  return {
    flight_id: form.flightId,
    type: form.type,
    delay_minutes: minutes,
    ...(form.severity ? { severity: form.severity } : {}),
    ...(description ? { description } : {}),
    idempotency_key: idempotencyKey,
  };
}

/**
 * Report a disruption on one of the airport's departing network flights. The
 * backend propagates it through the connected-flight graph and generates each
 * affected airport's proposals; nothing is approved or executed.
 */
export function ReportNetworkDisruption({ airport, departures, busy, onSubmit, onCancel }: {
  airport: string;
  departures: FlightMovement[];
  busy: boolean;
  onSubmit: (request: ReportNetworkDisruptionRequest) => void;
  onCancel: () => void;
}) {
  const flights = useMemo(() => reportableDepartures(departures), [departures]);
  const [flightId, setFlightId] = useState(flights[0]?.flight_instance_id ?? '');
  const [type, setType] = useState<DisruptionType>('AIRCRAFT_FAULT');
  const [delay, setDelay] = useState('90');
  const [severity, setSeverity] = useState<'' | DisruptionSeverity>('');
  const [description, setDescription] = useState('');
  const [error, setError] = useState<string | null>(null);
  // One key per form: a double submit or a retry after a network error reports once.
  const [key] = useState(() => newIdempotencyKey());

  const submit = (event: FormEvent) => {
    event.preventDefault();
    const result = buildReport({ flightId, type, delay, severity, description }, key);
    if (typeof result === 'string') {
      setError(result);
      return;
    }
    setError(null);
    onSubmit(result);
  };

  return (
    <form className="report-form report-form--network" onSubmit={submit} noValidate aria-label="Report shared disruption">
      <label className="field">
        <span className="field__label">Flight (departing {airport})</span>
        <select className="select" value={flightId} onChange={(e) => setFlightId(e.target.value)} disabled={busy || flights.length === 0}>
          {flights.length === 0 && <option value="">No open departures</option>}
          {flights.map((f) => (
            <option key={f.flight_instance_id} value={f.flight_instance_id}>
              {f.flight_number} · {localClock(f.scheduled_time_local)} → {f.counterpart_airport}
            </option>
          ))}
        </select>
      </label>
      <label className="field">
        <span className="field__label">Type</span>
        <select className="select" value={type} onChange={(e) => setType(e.target.value as DisruptionType)} disabled={busy}>
          {DISRUPTION_TYPES.map((t) => <option key={t} value={t}>{titleCase(t)}</option>)}
        </select>
      </label>
      <label className="field">
        <span className="field__label">Expected delay (min)</span>
        <input className="input" type="number" min={5} max={1440} value={delay} onChange={(e) => setDelay(e.target.value)} disabled={busy} />
      </label>
      <label className="field">
        <span className="field__label">Severity</span>
        <select className="select" value={severity} onChange={(e) => setSeverity(e.target.value as '' | DisruptionSeverity)} disabled={busy}>
          <option value="">From the delay</option>
          {SEVERITIES.map((s) => <option key={s} value={s}>{titleCase(s)}</option>)}
        </select>
      </label>
      <label className="field report-form__wide">
        <span className="field__label">Description (optional)</span>
        <input className="input" maxLength={255} value={description} onChange={(e) => setDescription(e.target.value)} disabled={busy} placeholder="e.g. hydraulic fault, rectification in progress" />
      </label>
      <div className="report-form__actions">
        <button type="submit" className="button button--primary button--small" disabled={busy || flights.length === 0}>
          {busy ? 'Reporting…' : 'Report and propagate'}
        </button>
        <button type="button" className="button button--ghost button--small" onClick={onCancel} disabled={busy}>Cancel</button>
      </div>
      {error && <span className="field__error" role="alert">{error}</span>}
    </form>
  );
}
