import type { NetworkDisruption } from '../../api/types';
import { titleCase } from '../../utils/format';
import { severityTone } from '../../utils/liveData';
import { hopLabel } from '../../utils/propagation';
import { StatusBadge } from '../common/StatusBadge';
import { disruptionTone } from '../operations/DisruptionsPanel';

/** Shared and single-flight disruptions of the user's airport, with hops and what awaits the user. */
export function DisruptionList({ rows, selectedAirport, onOpen }: {
  rows: NetworkDisruption[];
  selectedAirport: string;
  onOpen: (row: NetworkDisruption) => void;
}) {
  return (
    <div className="table-wrap">
      <table className="table" data-testid="network-disruptions">
        <thead>
          <tr>
            <th>Flight</th>
            <th>Route</th>
            <th>Type</th>
            <th>Delay</th>
            <th>Airports (hop)</th>
            <th title="Hop of the selected airport">Here</th>
            <th>Awaiting you</th>
            <th>Status</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((row) => {
            const here = row.airports?.find((a) => a.airport === selectedAirport);
            return (
              <tr key={row.id} className="is-clickable" onClick={() => onOpen(row)}>
                <td className="table__strong">
                  <button type="button" className="row-link" onClick={(event) => { event.stopPropagation(); onOpen(row); }}>
                    <span className="code">{row.flight_number ?? `#${row.id}`}</span>
                  </button>
                  <div className="details__muted">
                    {row.workflow === 'NETWORK' ? 'Shared' : 'Single flight'}
                    {row.reported_by ? ` · ${row.reported_by}` : ''}
                  </div>
                </td>
                <td>{row.origin_airport ?? '—'} → {row.destination_airport ?? '—'}</td>
                <td>
                  {titleCase(row.type)}
                  {row.severity && <div><StatusBadge tone={severityTone(row.severity)}>{titleCase(row.severity)}</StatusBadge></div>}
                </td>
                <td>{row.delay_minutes ? `${row.delay_minutes} min` : '—'}</td>
                <td>
                  {row.airports?.length ? (
                    <span className="chip-list">
                      {row.airports.map((a) => (
                        <span key={a.airport} className={`chip chip--static${a.mine ? '' : ' chip--muted'}`} title={`${a.airport}: ${hopLabel(a.hop)}`}>
                          {a.airport}·{a.hop}
                        </span>
                      ))}
                    </span>
                  ) : <span className="text-muted">—</span>}
                </td>
                <td>{here ? hopLabel(here.hop) : <span className="text-muted">—</span>}</td>
                <td>
                  {row.pending_for_me > 0
                    ? <StatusBadge tone="warning">{row.pending_for_me} to decide</StatusBadge>
                    : <span className="text-muted">—</span>}
                </td>
                <td>
                  <StatusBadge tone={disruptionTone(row.status)}>{titleCase(row.status)}</StatusBadge>
                  {row.propagation_status === 'FAILED' && <div><StatusBadge tone="danger">Propagation failed</StatusBadge></div>}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
