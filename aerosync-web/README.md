# AeroSync web dashboard

React + TypeScript dashboard for the Stage 1 operational network APIs: a hybrid
airport + flight graph, airport and flight details, searchable airport and
flight lists, an airport operations board and (Stage 3) sign-in with
airport-scoped access, disruptions and resolution approval.

The Streamlit app in `aerosync-dashboard/` is unchanged; this is a separate
front end on port 3000 (the port the backend's CORS configuration already allows).

## Run locally

Requires Node.js 20.19+ and the backend on `http://localhost:8080`.

```bash
cd aerosync-web
npm install
npm run dev            # http://localhost:3000
```

The dev server proxies `/api` to `BACKEND_URL` (default `http://localhost:8080`):

```bash
BACKEND_URL=http://localhost:8081 npm run dev
```

| Variable | Used by | Purpose |
|----------|---------|---------|
| `BACKEND_URL` | `vite.config.ts` (dev server and `vite preview`) | Where `/api` is proxied. |
| `VITE_API_BASE_URL` | browser bundle, build time | Optional. Call the backend directly (e.g. `http://localhost:8080`) instead of through the proxy. Leave empty for same-origin `/api`. |
| `BACKEND_UPSTREAM` | Docker image (nginx) | Where nginx proxies `/api` (default `http://backend:8080`). |

## Sign-in and airport access

The dashboard has no data of its own: every request goes to the backend with
the user's token, and the backend decides what the user may see (see
[`aerosync-backend/docs/SECURITY.md`](../aerosync-backend/docs/SECURITY.md)).
For local accounts, enable the backend's demo users (root README, "Sign in").

- **Login page.**
  - Username and password are checked in the form, then by
    `POST /api/auth/login`.
  - Wrong credentials, a locked account (429) or an unreachable backend each
    get their own message. Passwords are never stored.
- **Session.**
  - The token, its expiry and the user profile are kept in `sessionStorage`
    (`aerosync.session`): a reload keeps you signed in, closing the tab signs
    you out, and other tabs need their own sign-in.
  - On start the session is checked with `GET /api/auth/me`.
  - The session ends at the token's expiry, on **Sign out** (profile menu) or
    on any 401. The login page then says why (expired, signed out, account
    disabled).
- **Protected routes.** No page, not even its layout, renders without a
  session.
- **Airport selector** (top bar).
  - It only lists the airports assigned to the user and is shown as a plain
    label when there is only one. The choice is remembered per user.
  - Switching airports clears the previous airport's data and graph state.
    Network, flights, disruptions and operations are loaded for the selected
    airport only.
- **403.** A deep link or a hand-edited `?airport=` / flight id for another
  airport shows "Not authorized"; the other endpoint airport of a flight only
  shows its name, not its operations.
- **Disruptions panel** (`#/operations`): active disruptions of the airport.
  Operations controllers can propose, approve (applies gate and crew changes)
  or reject a resolution and report a disruption; viewers see a read-only
  notice. Flights departing elsewhere are marked as handled by their departure
  airport.

The Docker image's nginx sends a Content-Security-Policy that only allows the
app's own scripts and same-origin connections (`connect-src 'self'`). If you
build with `VITE_API_BASE_URL` pointing at another origin, add that origin to
`connect-src` in `nginx/default.conf.template`.

## Scripts

| Command | What it does |
|---------|--------------|
| `npm run dev` | Vite dev server with the `/api` proxy |
| `npm run build` | Type-check (`tsc --noEmit`) and production build into `dist/` |
| `npm run preview` | Serve `dist/` on port 3000 with the same proxy |
| `npm test` | Vitest unit and component tests (no backend needed; API calls are stubbed) |
| `npm run typecheck` | TypeScript only |

## Docker

`docker compose up web` builds the app and serves it with nginx on
`http://localhost:3000`; nginx proxies `/api` to the `backend` service.
After the first `npm install`, commit `package-lock.json` so the image build
uses `npm ci`.

## Pages

| Route | Content |
|-------|---------|
| `#/dashboard` | Metric cards (airports, flights, route edges, dependency edges for the date) and the network graph with the details panel |
| `#/network` | Full-size graph. Deep links: `?airport=BLR`, `?flight=<flight_instance_id>&depth=2`, `?flight=<id>&view=affected&horizon=24`, `?select=BOM` |
| `#/airports` | Searchable airport list with daily movements and dependency counts |
| `#/flights` | Flight instances of the date; filters for airport, status, delay status and airline |
| `#/operations?airport=BLR` | Departures/arrivals board, gates and disruptions of one of your airports |
| `#/disruptions` | Shared disruptions reaching the selected airport (reported there or propagated from other airports), report form, operator activity |
| `#/disruptions?id=42` | One shared disruption: summary, airports and hops, connected-flight diagram, your airport's proposals, upstream decisions, local impact, approval history, activity |
| `#/settings` | Signed-in account, connection, data window and data origin information |

The operating date (top bar) applies to every page. It starts at the backend's
`service_date`; the top bar shows the backend's `data_window`, and a date
without flights shows an empty state with a link to the first date that has data.

## Graph

- **Airport** nodes (blue) at schematic geographic positions; **flight** nodes
  (green, amber when delayed, red when cancelled or diverted) on the line
  between their origin and destination.
- **Route** edges: `DEPARTS_FROM` airport → flight and `ARRIVES_AT`
  flight → airport (solid blue arrows).
- **Dependency** edges between flights, dashed in orange tones with a
  different dash per type: `AIRCRAFT_ROTATION`, `PASSENGER_CONNECTION`,
  `CREW_ROTATION`, `OPERATIONAL_CONSTRAINT`. Each type can be toggled.
- Selecting a node opens its details and highlights its direct neighbours.
- Scopes come from the backend views: national network, airport
  (`/api/graph/airports/{iata}`), flight dependencies
  (`/api/graph/flights/{id}?depth=1..3`) and affected flights
  (`/api/graph/flights/{id}/affected`, 6/12/24 h horizon). Upstream flights
  are drawn grey, downstream flights orange.
- The national view shows one two-hour departure window at a time (several
  hundred flights a day would be unreadable at once); "All day (routes)"
  shows one line per city pair instead.

## Live data and monitoring (Stage 4)

Everything below comes from the backend; the dashboard never simulates a
live value. See `aerosync-backend/docs/LIVE_DATA.md` for the sources.

- **Status bar** (under the top bar, every page, from `GET /api/system/status`
  every 30 s): data mode (Synthetic / Hybrid / Live data), each external feed
  (live aircraft, flight records, weather) with its state and last successful
  ingestion, the disruption monitor, database or prediction service outages,
  and when the status was refreshed. When a refresh fails, the last values
  stay and "Not refreshed since …" is shown.
- **Airport live panel** (Dashboard and Operations, for the selected airport
  only): the latest weather **observation** with its time and source, the
  forecast in a separate block labelled as a prediction, and aircraft within
  60 km with phase, altitude, speed, distance and age (60 s refresh). A
  missing source is shown as unavailable or off, never filled in. ATC
  callsigns are shown without an invented flight number.
- **Graph**: refreshed in the background every 2 min (the last good data
  stays on screen if a refresh fails). Flights from an external source are
  drawn as dark-outlined diamonds, flights with an open disruption get a red
  ring; the footer shows the number of active disruptions, the data sources
  and the time of the last refresh. Flight details show the source, callsign,
  transponder and import time of imported flights, and the open disruption.
- **Operations → Disruptions**: severity, confidence, delay, who or what
  detected it (monitor rule, controller, simulation) and when, a "New" badge
  for the last 15 minutes, auto-refresh every 60 s. Advisory disruptions of
  network flights have no actions. Only an operations controller of the
  departure airport sees propose/approve/reject; the backend checks again.
- **Flights**: source badge per flight; imported flights show "n/a" for the
  delay because the source has no timetable.
- **Settings → Data sources**: mode, every feed with interval, last run counts
  and skip reasons, the monitor, database and prediction service.

Polling pauses while the browser tab is hidden. Live endpoints are never
cached and always ask for one airport of the user; switching airports drops
the previous airport's data.

## Shared disruptions and live updates (Stage 5)

See `aerosync-backend/docs/SHARED_DISRUPTIONS.md` for the backend side.

- **Disruptions page**: a disruption reported on a departure of your airport
  (form with a one-time idempotency key, so a double click reports once)
  propagates through the recorded flight dependencies up to the configured
  depth (two hops by default). The list shows, per disruption, the airports
  reached with their hop, the hop of the selected airport and how many
  proposals wait for you.
- **Detail**: the airports table; a diagram with one column per hop (and a
  dashed column for the first hop that is *not* propagated) and directed edges
  coloured by dependency type; the flights table with slack, expected delay and
  decisions; per own airport, its proposals (action, flights, reason, expected
  impact, trade-offs, constraints checked, upstream decisions assumed, status,
  revision). Controllers **Accept** after a confirmation that says accepting
  does not execute anything or approve other airports' proposals, **Reject**
  with a required reason, and **Execute** accepted proposals AeroSync can carry
  out; advisory proposals are labelled as such and have no Execute. Each
  request shows its own progress and result; a 409 (someone else decided
  first, the proposal is out of date) is shown as a conflict and the latest
  state is loaded. Superseded proposals are kept, collapsed, for the audit
  trail. Viewers see everything read-only.
- **Upstream decisions** of airports nearer the origin, the **local impact**
  (your departures and arrivals among the propagated flights), the **approval
  history** (including rejections and supersessions) and the **activity**
  (paged, from the database).
- **Dashboard**: active shared disruptions, proposals awaiting you, recorded
  decisions and recent activity of the selected airport.
- **Live updates**: one Server-Sent Events connection per signed-in session
  (`src/realtime/eventStream.ts`, read with `fetch` so the token stays in the
  `Authorization` header). The indicator shows Live / Reconnecting; after a
  reconnect (exponential back-off, `Last-Event-ID`) the open views re-read
  their data, so nothing depends on having received every event. Events only
  tell a view *when* to reload; what it shows always comes from the REST API.

## Model evaluation

See `aerosync-backend/docs/FLIGHT_STATUS_AND_EVALUATION.md` for the backend side.

- **Model Evaluation page** (`#/evaluation`): look up a flight's status from
  Aviationstack (values the provider did not report are labelled *Not
  reported*), record a pre-departure prediction (operations roles), fetch
  outcomes, and read the real-world metrics.
  - Every lookup clears the previous result, error and messages first; an
    invalid flight number shows only the input error; a second submit while a
    lookup runs is ignored (`utils/evaluationLookup.ts`).
  - A prediction is recorded for the **record selected in the result**
    (flight, date and departure airport), never the form fields. With several
    upcoming instances nothing is preselected; instances already recorded,
    past, departed, or at airports the model cannot encode are not offered.
  - Times are shown in the departure airport's zone with the zone named
    (`18 Nov 08:20 GMT`, `Europe/London`); when the zone is unknown, in UTC
    labelled as such. The stored values stay UTC.
  - *Prediction recorded* (when the prediction was made, with the lead time
    before departure) and *Probability* are separate columns; there is no
    predicted departure time. *Inputs* opens a row with each input's value,
    source, category (observed, provider-sourced, reference data, imputed) and
    the exact reason it was used.
  - Counts per input group (all, fully observed, with imputed inputs) are
    always shown and the metrics can be restricted to one group; rates,
    ROC-AUC and the Brier score are *Withheld* until enough flights have an
    actual outcome (the rule is explained), *Undefined* when their denominator
    is zero; ROC-AUC needs both classes; MAE/RMSE are not applicable to a
    probability model.
  - An ML-service outage and an Aviationstack outage are announced
    separately (from the system status and from the error code of a failed
    request), with *Retry* where repeating can help; recorded predictions and
    outcomes stay visible.
- The page says plainly that interactive delay predictions, SHAP
  explanations, GNN cascade risk and RAG evidence belong to the Streamlit
  dashboard; this app does not show or imitate them.
- **Status bar / Settings**: the Aviationstack feed with its state and the
  requests used this month. The API key stays on the backend.

## Code layout

```
src/
  api/          types mirroring the backend DTOs, fetch client (bearer token, errors, timeouts), request cache, endpoints
  auth/         session storage, AuthStore (login, restore, logout, expiry), credential validation, AuthProvider
  graph/        layout.ts and model.ts (pure: response -> drawable graph), style.ts, NetworkGraph.tsx (Cytoscape)
  components/   layout (sidebar, top bar), common (cards, states, legend), details panels, graph panel
  pages/        one component per route
  hooks/        resource loading, polling (Poller), hash routing, graph scope loading, backend status
  state/        signed-in airport selection, operating date context (with background refresh), system status, selection and scope types, live events (Stage 5)
  components/status, components/live   Stage 4 status bar and airport live panel
  components/disruptions   Stage 5 disruption list, detail, diagram, proposal card, history, activity, report form
  realtime/     SSE parser and the reconnecting event-stream client (Stage 5)
  utils/        formatting, filters, live-data labels (liveData.ts)
  test/         fixtures used only by tests
```

Each network response is fetched once per airport and date and cached for 60 s
(the cache is emptied on sign-in and sign-out);
concurrent requests for the same URL share one request and failed requests
are never cached. The dashboard contains no mock data: everything shown comes
from the backend, and the "Synthetic data" badge reflects the backend's
`synthetic_data` flag.
