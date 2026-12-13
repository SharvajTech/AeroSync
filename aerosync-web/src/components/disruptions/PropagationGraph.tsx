import type { DependencyType, PropagationTree } from '../../api/types';
import { clockInZone, dependencyShortLabel } from '../../utils/format';
import { clip, layoutPropagation, shortActionLabel, shortStatus } from '../../utils/propagation';

const EDGE_COLORS: Record<string, string> = {
  AIRCRAFT_ROTATION: '#2563eb',
  PASSENGER_CONNECTION: '#ea580c',
  CREW_ROTATION: '#7c3aed',
  OPERATIONAL_CONSTRAINT: '#6b7280',
};

/**
 * The flights a shared disruption reached, by hop, with the dependencies it
 * travelled along (direction source → target). The column after the maximum
 * depth is shown empty on purpose: propagation stops there.
 */
export function PropagationGraph({ tree, highlightAirports = [], timeZone = 'Asia/Kolkata' }: {
  tree: PropagationTree;
  /** The user's airports: their flights are outlined. */
  highlightAirports?: string[];
  timeZone?: string;
}) {
  const layout = layoutPropagation(tree);
  const mine = new Set(highlightAirports);
  return (
    <figure className="hop-graph" aria-label={`Connected flights up to ${tree.max_depth} hops`}>
      <div className="hop-graph__scroll">
        <svg
          className="hop-graph__svg"
          width={layout.width}
          height={layout.height}
          viewBox={`0 0 ${layout.width} ${layout.height}`}
          role="img"
          aria-labelledby="hop-graph-title"
          data-testid="propagation-graph"
        >
          <title id="hop-graph-title">
            {`Propagation of disruption ${tree.disruption_id}: ${tree.flights.length} flights, maximum depth ${tree.max_depth}`}
          </title>
          <defs>
            {Object.entries(EDGE_COLORS).map(([type, color]) => (
              <marker key={type} id={`arrow-${type}`} viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
                <path d="M 0 0 L 10 5 L 0 10 z" fill={color} />
              </marker>
            ))}
          </defs>
          {layout.columns.map((column) => (
            <g key={column.hop} className={column.beyondLimit ? 'hop-graph__column hop-graph__column--beyond' : 'hop-graph__column'}>
              <rect x={column.x - 8} y={4} width={layout.nodeWidth + 16} height={layout.height - 8} rx={10} />
              <text x={column.x + layout.nodeWidth / 2} y={24} textAnchor="middle" className="hop-graph__column-label">
                {column.label}
              </text>
            </g>
          ))}
          {layout.edges.map((edge) => (
            <g key={edge.id} className="hop-graph__edge" data-type={edge.type}>
              <path d={edge.path} fill="none" stroke={EDGE_COLORS[edge.type] ?? '#6b7280'} strokeWidth={2} markerEnd={`url(#arrow-${edge.type})`} />
              <text x={edge.labelX} y={edge.labelY} textAnchor="middle" className="hop-graph__edge-label">
                {dependencyShortLabel(edge.type as DependencyType)}
              </text>
            </g>
          ))}
          {layout.nodes.map(({ flight, x, y }) => {
            const own = mine.has(flight.origin) || mine.has(flight.destination);
            const decided = flight.decisions.filter((d) => d.status !== 'PENDING' && d.status !== 'SUPERSEDED');
            return (
              <g
                key={flight.flight_id}
                className={`hop-graph__node${flight.hop === 0 ? ' hop-graph__node--root' : ''}${own ? ' hop-graph__node--mine' : ''}`}
                transform={`translate(${x}, ${y})`}
                data-testid={`hop-node-${flight.flight_number}`}
                data-hop={flight.hop}
              >
                <rect width={layout.nodeWidth} height={layout.nodeHeight} rx={8} />
                <text x={10} y={18} className="hop-graph__flight">{flight.flight_number}</text>
                <text x={layout.nodeWidth - 10} y={18} textAnchor="end" className={flight.expected_delay_minutes > 0 ? 'hop-graph__delay' : 'hop-graph__delay hop-graph__delay--none'}>
                  {flight.expected_delay_minutes > 0 ? `+${flight.expected_delay_minutes} min` : 'on time'}
                </text>
                <text x={10} y={37} className="hop-graph__route">
                  {`${flight.origin} → ${flight.destination} · ${clockInZone(flight.scheduled_departure, timeZone)}`}
                </text>
                <text x={10} y={56} className="hop-graph__meta">
                  {clip(decided.length > 0
                    ? `${decided[0].airport}: ${shortActionLabel(decided[0].action_type)} · ${shortStatus(decided[0].status)}${decided.length > 1 ? ` +${decided.length - 1}` : ''}`
                    : flight.aircraft_registration ?? flight.status, 30)}
                </text>
                <title>{flight.impact_note ?? `${flight.flight_number} hop ${flight.hop}`}</title>
              </g>
            );
          })}
        </svg>
      </div>
      <figcaption className="hop-graph__caption">
        {Object.entries(EDGE_COLORS).map(([type, color]) => (
          <span key={type} className="hop-graph__legend">
            <span className="hop-graph__swatch" style={{ background: color }} aria-hidden /> {dependencyShortLabel(type as DependencyType)}
          </span>
        ))}
        <span className="hop-graph__legend text-muted">
          Arrows point from the delayed flight to the flight that depends on it. Maximum depth {tree.max_depth}.
        </span>
      </figcaption>
    </figure>
  );
}
