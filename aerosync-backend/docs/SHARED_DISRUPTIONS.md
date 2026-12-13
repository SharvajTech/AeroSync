# Shared disruptions, two-hop propagation and per-airport decisions (Stage 5)

A disruption of one flight of the operational network (Stage 1
`flight_instances`) is shared with every airport it reaches through the
recorded flight dependencies, up to a configurable depth (default **2 hops**).
Each reached airport gets **its own** proposals, which only its operations
controllers can accept or reject. Decisions flow downstream: an airport's
proposals are re-generated when an airport nearer the origin decides. Every
operator works on the same PostgreSQL records; a Server-Sent Events stream
tells the open dashboards when to read them again.

Nothing is executed automatically. Accepting records a decision; executing an
accepted proposal is a separate, explicit step, and only some proposals can be
executed by AeroSync at all (the others are marked advisory).

```
 hop 0 (origin)            hop 1                       hop 2                    hop 3: not propagated
 BOM  AI101 BOM→BLR ──rotation──▶ BLR  AI102 BLR→DEL ──rotation──▶ DEL  AI103 DEL→HYD ··▶ HYD AI104 …
                   ╲──passenger connection──▶ BLR  AI301 BLR→HYD   (HYD is reached at hop 2 by AI301's arrival)
```

## 1. Where things live

| Concern | Code |
|---|---|
| Propagation over the graph | `propagation/PropagationPlanner` (uses the Stage 1 `graph/DependencyTraversal`), `NetworkData`/`JpaNetworkData` |
| Proposals per airport | `propagation/ProposalEngine`, `JpaSwapCandidateFinder`, `BasisFingerprint`, `DecisionEffects`, `PlannedChanges` |
| Workflow (report, propagate, generate, refresh, resolve) | `propagation/DisruptionWorkflowService` |
| Accept / reject / execute | `propagation/ProposalDecisionService`, `ProposalExecutor` |
| Read models and visibility | `propagation/DisruptionQueryService`, `DisruptionVisibility` |
| Monitor hand-off (Stage 4 detections of network flights) | `propagation/PropagationMonitorHandoff`, `monitoring/NetworkDisruptionHandoff` |
| Events (outbox, broker, SSE) | `events/EventPublisher`, `EventBroker`, `EventStreamController`, `SseEventSink` |
| REST | `controller/DisruptionController` (extended), `ProposalController`, `ActivityController` |
| Schema | `db/migration/V5__disruption_propagation_and_decisions.sql` |
| React | `aerosync-web/src/pages/DisruptionsPage.tsx`, `components/disruptions/*`, `realtime/*`, `state/LiveEvents.tsx` |

The legacy single-flight workflow (`flights`, `/api/agents/*`,
`ResolutionAlgorithmService`) is unchanged. A disruption with
`flight_instance_id` set is a **NETWORK** disruption (this document); one
without it is a **SINGLE_FLIGHT** disruption of the agent workflow.

## 2. Database (Flyway V5)

V5 only adds; nothing existing is dropped or rewritten.

* `disruptions` (existing) gains `idempotency_key` (unique when present),
  `reported_by`, `propagation_status` (`PENDING`/`COMPLETE`/`FAILED`),
  `propagation_max_depth` (0..4), `propagated_at`, `propagation_note`,
  `updated_at`.
* `disruption_airports` — one row per airport reached: `hop` (smallest),
  `involvement` (`ORIGIN`, `DEPARTURES`, `ARRIVALS`,
  `DEPARTURES_AND_ARRIVALS`), affected flights, largest expected delay,
  `proposal_status` (`PENDING`/`GENERATED`/`NONE_NEEDED`/`FAILED`) and note.
* `disruption_propagations` — one row per propagated flight: hop, parent
  flight, dependency it was reached through (`via_dependency_id`, type),
  `path` (JSONB flight ids from the root), slack, expected delay, status.
* `resolution_proposals` — airport-specific proposals: `airport_code`, `hop`,
  `revision`, `action_type`, `action_key`, title, reason, JSONB
  `affected_flight_ids`, `expected_impact`, `trade_offs`,
  `constraints_checked`, `upstream_decisions`, `planned_changes`,
  `executable`, `status` (`PENDING`, `ACCEPTED`, `REJECTED`, `SUPERSEDED`,
  `EXECUTED`), `basis_fingerprint`, `version` (optimistic lock), decided /
  executed / superseded by-at-reason. `EXECUTED` requires `executed_at`;
  `(disruption, airport, basis, action)` is unique.
* `proposal_decisions` — append-only audit: every accept, reject, execute and
  every supersession of a decided proposal, with actor, reason and the
  proposal version the decision was made on. Rejections are never deleted.
* `operational_events` + `operational_event_airports` — the transactional
  outbox and its audience (which airports may receive each event).

All identifiers are the stable database ids (`flight_instances.flight_id`,
`airports.iata_code`); no second flight dataset exists.

## 3. Propagation

`PropagationPlanner.plan(root, delay, settings, effects, data)`:

1. Finds the flights reached **downstream** from the disrupted flight with
   the Stage 1 `DependencyTraversal` (breadth-first; horizon 24 h; at most
   200 flights). Only recorded `flight_dependencies` are followed, in their
   direction (source → target) and with their type. Sharing an airport is
   never a connection.
2. **Hop** = shortest number of dependencies from the disrupted flight,
   counted through flights that could be loaded. Flights beyond `max-depth`
   are not propagated; the note says when further flights exist.
3. Expected delay per flight. For every dependency
   `passed on = max(0, incoming delay − slack)`, with
   `slack = scheduled gap − minimum connection` (the dependency's own minimum,
   else the defaults 35 min turnaround / 40 min crew / 45 min passengers).
   Aircraft, crew and passengers continue after the source **arrives**, so
   their gap is source arrival → target departure; an operational constraint
   between two departures from the same airport is measured between the
   departures. By type:
   * **aircraft rotation**: the whole shortfall (the aircraft must be there);
   * **crew rotation**: the whole shortfall, unless an accepted decision
     arranged a reserve crew for the flight (then nothing passes on through
     the crew; other dependencies still count);
   * **operational constraint**: `impact_weight` (clamped to 0..1) × the
     shortfall: a shared resource that can be partly worked around. The impact
     weight never scales the other types (it only ranks paths);
   * **passenger connection**: **no delay** is passed on (the connecting
     flight does not wait by itself); when the shortfall is positive the
     passengers are at risk (shortfall, `connecting_passengers` from the
     dependency metadata), handled by hold/rebook proposals.

   A flight with several incoming dependencies takes the **strongest**
   constraint (the largest delay passed on; on a tie the tighter slack), not
   the one the search happened to visit first: all dependencies among the
   reached flights are evaluated in dependency order (every flight after all
   flights it depends on, earliest departure first), including dependencies
   between two flights at the maximum depth. The flight records that
   dependency as its cause and parent, and its path follows the strongest
   dependencies. Then:
   * a recorded delay larger than the induced one is kept (and is what
     travels on);
   * cancelled or diverted flights carry no delay onwards;
   * a flight that already departed keeps its recorded delay (a fact, no
     longer moved by upstream changes) and passes that on to the flights that
     wait for it;
   * a loop in the data (a flight that would wait for itself) is broken at the
     earliest flight and reported; a dependency back into the disrupted flight
     is ignored and reported;
   * a connected flight that cannot be loaded stops the propagation along
     that branch; flights only reachable through it are not propagated (noted).

   The legacy cascade of the Stage 1 flights table (`CascadeService`) uses the
   same rule (`max(0, delay − slack)`, slack from the scheduled departures and
   the estimated block time); the former fixed 70 % multiplier is gone. Those
   legacy flights record no aircraft or crew relationship, so the dependency
   itself is reported as an assumption, and a flight that leaves before the
   delayed one can arrive is not cascaded.
4. **Airports**: a flight's departure airport is involved at its hop (the
   root's is the `ORIGIN`), its arrival airport at hop + 1 if that is within
   `max-depth`. Each airport keeps its smallest hop. With the default depth 2,
   BOM (0) → BLR (1) → DEL (2); the airport reached by hop 2's arrival (HYD)
   is not involved through that flight.
5. Accepted/executed upstream decisions are applied first
   (`DecisionEffects`): a re-time sets the flight's delay, a swap the delays
   after the swap, a hold or rebooking marks a connection handled, a crew
   reserve the crew dependency.

Each propagation run replaces the rows of the disruption in one transaction
and records `PROPAGATION_UPDATED` when the set of airports or flights changed.

## 4. Proposals

For each involved airport, `ProposalEngine` turns the plan into proposals for
the flights **departing** there (and, when nothing else is needed, arrivals):

| Action | Executable | When |
|---|---|---|
| `DELAY_ADJUSTMENT` (re-time) | yes | a departing flight has an expected delay |
| `AIRCRAFT_SWAP` | yes | aircraft-related root cause and a partner that passes the swap checks below and reduces the simulated network delay |
| `CONNECTION_HOLD` | yes | a passenger connection is at risk and holding ≤ 20 min saves it |
| `PASSENGER_REBOOKING` | advisory | a connection cannot be held |
| `CREW_REALLOCATION` | advisory | a crew rotation is broken |
| `ARRIVAL_REPLAN` | advisory | an arrival is ≥ 15 min late and no departure action is open at the airport |

### Aircraft swaps

A swap gives the delayed flight F the aircraft X of a later departure G from
the same airport (within `swap-window-hours`), and F's late aircraft A takes
over G once ready. The two aircraft exchange their **whole remaining
rotations** (every later leg, not a time window), so neither is left with
half of the other's day.

Candidate checks (`SwapFeasibility`, shared by generation and execution):

| Constraint | Rule | Data |
|---|---|---|
| Type | the same type, or a pair declared interchangeable in `aerosync.propagation.swap-compatible-types` (e.g. `A320\|A20N`) | aircraft type |
| Operator | X is operated by F's airline; A's operator flies G's airline | `aircraft.operating_airline`, schedule airline |
| Status | X is `ACTIVE`; A is not `RETIRED` (in `MAINTENANCE`/`GROUNDED` its readiness for G is the reported delay and the proposal says so as *Unknown*) | `aircraft.status` |
| Presence | the leg that brings X to the airport exists, ends there and is not cancelled or diverted; X is ready at its **recorded** actual arrival, else its estimated arrival, plus the minimum turnaround. With no leg in the previous 24 h only the aircraft record places it there (*Unknown*, not a live position). A schedule alone is never taken as proof | flight instances of X |
| No overlap | X's leg just before G must end at the airport (an aircraft that leaves before it is needed is no partner); flights or aircraft already part of an accepted swap are not offered again | rotation of X, decisions |
| Not affected | G itself is not delayed by the disruption, has not started | plan, status |
| Network | both remaining rotations are simulated (`PropagationPlanner.simulate`, up to 4 hops, same rules as a plan) with and without the swap; the swap must **reduce the total delay** of the flights it touches, however much it helps F alone. F keeps any delay from its other dependencies (crew, operational) | dependency graph |

Candidates are ranked by their net effect on the network (then the smaller
worst delay, then the earlier partner). Constraints the repository has no
data for are listed as **Unknown**, never as satisfied: planned maintenance
(no maintenance schedule), seat capacity and cabin configuration (not
recorded), and flights beyond the simulated depth. Availability known only
from a scheduled inbound is an **Estimate** and is re-checked on execution.

Execution (`ProposalExecutor`), only on an explicit *execute* after
acceptance, re-validates **everything before writing anything**: versions of
F and G, the aircraft still assigned, X still `ACTIVE`, X still able to be
there by F's approved departure (inbound re-read), both rotations still
starting with F and G and containing no leg that already left. Any failure
writes nothing, supersedes the proposal and answers 409 `flight_changed`.
The writes (both rotations, F's and G's delays, rotation metadata
`aircraft_registration`, the re-wired rotation dependencies) run in the
decision transaction: an error part-way rolls all of them back, and the
optimistic versions of the changed flights stop a concurrent change of the
same flights. The decision history, the `PROPOSAL_EXECUTED` event (with every
changed flight) and a log line record who applied it.

Advisory proposals say so on every screen ("Advisory · not executed by
AeroSync"); they can be accepted or rejected (the decision is recorded and
passed downstream) but never executed.

Every proposal records the upstream decisions it assumed
(`upstream_decisions`) and a **basis fingerprint**: SHA-256 over the
disruption (type, delay, depth, open/resolved) and the in-effect upstream
decisions. Proposals are stored once per `(airport, basis, action)`;
re-generation with the same basis changes nothing (idempotent).

## 5. Decisions

```
POST /api/proposals/{id}/accept   {"version": 0, "reason": "optional note"}
POST /api/proposals/{id}/reject   {"version": 0, "reason": "required, ≤ 1000 characters"}
POST /api/proposals/{id}/execute  {"version": 1}
```

* Only an `OPERATIONS_CONTROLLER` of the proposal's airport may decide
  (403 otherwise; 404 when the disruption is not visible at all). The airport
  comes from the stored proposal, never from the request.
* Each decision locks the disruption row (`SELECT … FOR UPDATE`), checks the
  version the operator saw (409 `version_conflict`), the status (409
  `invalid_state`) and the basis fingerprint (409 `stale_proposal`: the
  proposal is superseded and the new one should be reviewed), then writes the
  proposal (`@Version`), a `proposal_decisions` row and the event in **one**
  transaction.
* Accepting at BOM does not accept anything at BLR; BLR's pending proposals
  are re-generated with BOM's decision as an input (old ones `SUPERSEDED`,
  kept). The same holds from BLR to DEL. An airport's accepted (not executed)
  proposal that no longer fits the new upstream state is superseded, with a
  `SYSTEM` decision record and a `DECISION_SUPERSEDED` event.
* Execution applies the planned change to `flight_instances` (and, for a
  swap, re-wires the rotation dependencies) only if none of the flights
  changed since the proposal was made; otherwise nothing is applied, the
  proposal is superseded and the answer is 409 `flight_changed`. Executing
  twice is refused (version/status).
* The origin airport's controllers resolve the disruption
  (`POST /api/disruptions/{id}/resolve`); pending proposals are closed, the
  history stays.

Status of the disruption: `DETECTED` → `PROPOSED` (first proposals) →
`RESOLVING` (first acceptance at the origin) → `RESOLVED`.

## 6. Visibility and authorization (backend)

Enforced in `DisruptionVisibility`, `DisruptionQueryService` and the decision
service; the React app does not filter for security.

* A user sees a NETWORK disruption if one of their airports is involved or one
  of their flights is affected; otherwise 404 (its existence is not revealed).
* A user sees **all** proposals of their own airports, and of other airports
  only the **decided** ones (accepted, rejected, executed, superseded after a
  decision) at hops **nearer the origin** than their own (upstream). Downstream
  airports' proposals and decisions are visible only to users who have those
  airports.
* For other airports the disruption shows hop, involvement, affected flights,
  generation status and the counts of the proposals the user may see (that is,
  upstream decisions); their notes and pending proposals stay private.
* The event stream delivers an event only to users whose airports are in the
  event's stored audience (`operational_event_airports`); `?airports=` may only
  narrow the user's own scope (403 otherwise).

## 7. Real-time synchronization

* **Outbox**: `EventPublisher.publish(...)` writes `operational_events` inside
  the transaction that made the change, and wakes the broker after commit. A
  rolled-back change leaves no event; an event is never the only record of a
  decision.
* **Broker**: `EventBroker` (one daemon thread) reads new events every 2 s or
  when woken, and sends each to the subscriptions whose airports intersect the
  audience. Ids are increasing; each subscription never receives the same id
  twice.
* **Stream**: `GET /api/events/stream` (`text/event-stream`), JWT in the
  `Authorization` header (the React client uses `fetch`, so the token is never
  in a URL). Messages: `ready` (subscribed), `operational-event` (`id:` +
  JSON), `: keepalive` every 20 s, `resync` when more than 500 events were
  missed. The server closes each stream after 15 minutes; the client
  reconnects with `Last-Event-ID` and receives what it missed.
* **Client** (`aerosync-web/src/realtime/eventStream.ts`): exponential
  back-off 1 s → 30 s, stops on 401 (session ends) and 403, ignores ids it has
  already processed, and after every reconnect asks the open views to re-read
  their data from the REST API. Views never change state from an event payload
  alone.
* **Audiences**: `DISRUPTION_CREATED` → origin; propagation and status events →
  all involved airports; `PROPOSALS_GENERATED`, `PROPOSALS_SUPERSEDED`,
  `PROPOSAL_GENERATION_FAILED` → that airport; `PROPOSAL_ACCEPTED`,
  `PROPOSAL_REJECTED`, `PROPOSAL_EXECUTED`, `DECISION_SUPERSEDED` → that airport
  and the airports further downstream.
* nginx (`aerosync-web/nginx/default.conf.template`) proxies the stream
  without buffering (`proxy_buffering off`, `proxy_read_timeout 1h`).

No Kafka, Redis or WebSocket broker is needed: PostgreSQL is the queue, and a
second backend instance would deliver the same events from the same table.

## 8. API

All endpoints need `Authorization: Bearer <token>`. JSON is snake_case.
Errors: `{"error": "...", "status": 409, "code": "version_conflict", "details": {...}}`.

| Method | Endpoint | Answer |
|---|---|---|
| `GET` | `/api/disruptions?airport=` | unchanged (entities; now also lists disruptions propagated to the user's airports) |
| `GET` | `/api/disruptions?view=summary&airport=` | `DisruptionSummary[]` with `workflow`, `airports[]` (hop, involvement, counts), `my_hop`, `pending_for_me` |
| `POST` | `/api/disruptions` | body `{flight_id, type, delay_minutes (5..1440), severity?, description?, idempotency_key?}` (flight = `flight_instances` id departing one of the user's airports); **201** new and propagated, **200** when the key was seen before (409 `idempotency_conflict` if that key was used for another flight) |
| `GET` | `/api/disruptions/{id}` | `DisruptionSummary` |
| `GET` | `/api/disruptions/{id}/propagation` | `{root_flight_id, max_depth, propagation_status, flights[] (hop, parent, dependency type, path, slack, expected delay, visible decisions), edges[], airports[]}` |
| `GET` | `/api/disruptions/{id}/proposals?airport=` | `Proposal[]` the user may see (own airports: all; others: upstream decisions) |
| `POST` | `/api/disruptions/{id}/proposals/generate?airport=` | re-evaluates one of the user's airports (idempotent); controllers only |
| `GET` | `/api/disruptions/{id}/history?page=&size=` | `Page<Decision>` (size ≤ 100) |
| `GET` | `/api/disruptions/{id}/activity?page=&size=` | `Page<OperationalEvent>` of this disruption |
| `POST` | `/api/disruptions/{id}/resolve` | body `{reason?}`; origin controllers |
| `POST` | `/api/proposals/{id}/accept` \| `reject` \| `execute` | body `{version, reason}`; `Proposal` |
| `GET` | `/api/proposals?status=PENDING&airport=` | proposals of the user's own airports |
| `GET` | `/api/activity?airport=&page=&size=` | `Page<OperationalEvent>` for the user's airports |
| `GET` | `/api/events/stream?airports=` | Server-Sent Events (above) |

`Proposal`: `id, disruption_id, airport, hop, revision, action_type, title,
reason, affected_flight_ids, expected_impact, trade_offs, constraints[{name,
status, detail}], upstream_decisions[{proposal_id, airport, hop, action_type,
title, status, decided_by, decided_at}], planned_changes, executable, status,
version, created_at, updated_at, decided_at, decided_by, decision_reason,
executed_at, executed_by, superseded_at, superseded_reason, can_decide,
can_execute`.

Example (Docker Compose, demo accounts):

```bash
API=http://localhost:8082
login() { curl -s -X POST $API/api/auth/login -H 'Content-Type: application/json' \
  -d "{\"username\":\"$1\",\"password\":\"$AEROSYNC_DEMO_PASSWORD\"}" | jq -r .token; }
BOM=$(login bom.ops); BLR=$(login blr.ops)
FLIGHT=$(curl -s -H "Authorization: Bearer $BOM" "$API/api/airports/BOM/operations" | jq -r '.departures[0].flight_instance_id')
curl -s -X POST -H "Authorization: Bearer $BOM" -H 'Content-Type: application/json' $API/api/disruptions \
  -d "{\"flight_id\":\"$FLIGHT\",\"type\":\"AIRCRAFT_FAULT\",\"delay_minutes\":120,\"idempotency_key\":\"demo-1\"}" | jq '.airports'
curl -s -N -H "Authorization: Bearer $BLR" $API/api/events/stream      # in another terminal: BLR's live events
```

## 9. Configuration

| Property (environment variable) | Default | Meaning |
|---|---|---|
| `aerosync.propagation.max-depth` (`AEROSYNC_PROPAGATION_MAX_DEPTH`) | 2 | hops propagated (0..4) |
| `aerosync.propagation.horizon-hours` | 24 | how far after the disrupted departure |
| `aerosync.propagation.max-flights` | 200 | stop after this many flights (noted) |
| `aerosync.propagation.default-turnaround-minutes` / `-crew-connection-minutes` / `-passenger-connection-minutes` | 35 / 40 / 45 | when a dependency has no minimum |
| `aerosync.propagation.max-connection-hold-minutes` | 20 | longest hold proposed |
| `aerosync.propagation.swap-window-hours` | 6 | swap candidates' departure window |
| `aerosync.propagation.swap-compatible-types` (`AEROSYNC_PROPAGATION_SWAP_COMPATIBLE_TYPES`) | blank | aircraft types that may replace each other, e.g. `A320\|A20N,B738\|B38M`; blank = the same type only |
| `aerosync.propagation.enabled` | true | `false`: the Stage 4 monitor handles network flights as before (one advisory disruption per detection); operator reports still propagate |
| `aerosync.events.heartbeat-seconds` / `poll-millis` / `stream-minutes` | 20 / 2000 / 15 | event stream |

## 10. Failure handling

| Situation | What happens |
|---|---|
| Propagation throws (data error, database) | disruption kept with `propagation_status=FAILED` and the reason; `PROPAGATION_FAILED` to the involved airports; "Re-evaluate" retries |
| One airport's proposal generation fails | that airport is `FAILED` with a note and `PROPOSAL_GENERATION_FAILED`; other airports are unaffected |
| Two operators decide the same proposal | row lock + version: one succeeds, the other gets 409 `version_conflict` and the UI reloads |
| Decision on a view that is out of date | 409 (`version_conflict`, `invalid_state` or `stale_proposal`); the newer state is never overwritten |
| Upstream decision changes after a downstream one | downstream pending proposals superseded and re-generated; affected accepted ones superseded with an audit record |
| Flight changed before execution | nothing applied, proposal superseded, 409 `flight_changed` |
| Duplicate report (double click, retry) | same idempotency key → the existing disruption (200) |
| Monitor detects consequences propagation already covers | not opened separately (hand-off) |
| Dependency loops | evaluated once each; the dependency closing the loop is ignored and reported |
| Connected flight could not be loaded | propagation stops there and says so |
| Stream disconnects | client reconnects with back-off and `Last-Event-ID`, then re-reads; > 500 missed events → `resync` |
| Token expires during a stream | the next reconnect gets 401; the session ends in the UI |

## 11. Tests

* Pure Java (no Spring): `PropagationPlannerTest`, `ProposalEngineTest`,
  `DisruptionWorkflowTest`, `ProposalDecisionTest`, `EventBrokerTest`,
  `DisruptionQueryTest` — two-hop BOM→BLR→DEL, loops, depth limit, delay
  absorption, decision propagation and supersession, authorization,
  concurrent decisions and reports, stale proposals, execution and swap
  re-wiring, failure isolation, event audiences, replay; strongest
  constraint over several paths, dependencies at the depth limit, loops,
  missing, departed and diverted flights, reserve crews, dependency-specific
  minimum connections, impact weights. `AircraftSwapTest`: every swap
  constraint, network simulation and ranking, re-validation on execution,
  full rotation exchange, double and concurrent execution.
* Spring/H2: `network/AircraftSwapRollbackIntegrationTest` — a write that
  fails part-way through a swap leaves nothing changed.
* Spring/H2 over HTTP: `network/SharedDisruptionIntegrationTest` — the
  scenario with independently authenticated BOM, BLR, DEL, HYD, CCU and viewer
  sessions, authorization, idempotency, concurrent accepts, and three live
  event streams kept in sync (replay with `Last-Event-ID`).
* PostgreSQL: `FlywayMigrationPostgresTest` applies V1–V6 and checks the new
  constraints (CI runs it against PostgreSQL 16).
* React (Vitest): event-stream client (reconnect, back-off, dedupe, 401/403),
  SSE parser, API calls and conflict handling, propagation layout and
  visibility helpers, proposal, history, activity and dashboard views.
