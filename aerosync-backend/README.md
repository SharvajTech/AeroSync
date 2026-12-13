# AeroSync backend

Spring Boot service (Java 17, PostgreSQL, Flyway) behind the dashboard: flights
and disruptions, the resolution engine (proposal → approval → execution), the
operational network graph, sign-in with airport-scoped access, and, from
Stage 4, live data ingestion and disruption monitoring.

| Document | Content |
|----------|---------|
| [`docs/OPERATIONAL_NETWORK.md`](docs/OPERATIONAL_NETWORK.md) | Stage 1: graph model, schema, graph API, synthetic network |
| [`docs/SECURITY.md`](docs/SECURITY.md) | Stage 3: JWT sign-in, roles, airport scope, users |
| [`docs/LIVE_DATA.md`](docs/LIVE_DATA.md) | Stage 4: data modes, OpenSky ingestion, weather, disruption monitoring, status API, configuration, limitations |
| [`docs/SHARED_DISRUPTIONS.md`](docs/SHARED_DISRUPTIONS.md) | Stage 5: two-hop propagation over the dependency graph, slack-aware delay rules, aircraft swaps, per-airport proposals and decisions, concurrency, real-time events (SSE), API contracts, failure handling |
| [`docs/FLIGHT_STATUS_AND_EVALUATION.md`](docs/FLIGHT_STATUS_AND_EVALUATION.md) | Aviationstack flight status (client, plans, budget, cache, storage) and the real-world evaluation of the delay model (leakage rules, delay definition, metrics, limitations) |

## Run

```bash
# PostgreSQL must be running; credentials come from the environment
export DB_HOST=localhost DB_PORT=5432 DB_NAME=aerosync DB_USER=postgres DB_PASSWORD=...
export JWT_SECRET=$(openssl rand -base64 48)
./mvnw spring-boot:run            # http://localhost:8080
```

With Docker Compose from the repository root the backend is on host port
8082 (`docker compose up -d --build`, settings in `.env`; see `.env.example`).
Without further settings it runs in `SYNTHETIC` mode and needs no external
API. For live data set `AEROSYNC_DATA_MODE=HYBRID` (or `LIVE`) and, ideally,
`OPENSKY_CLIENT_ID` / `OPENSKY_CLIENT_SECRET` and `WEATHER_API_KEY`
(details in [`docs/LIVE_DATA.md`](docs/LIVE_DATA.md)). Flight status and the
real-world evaluation need `AVIATIONSTACK_API_KEY` (backend environment only;
see [`docs/FLIGHT_STATUS_AND_EVALUATION.md`](docs/FLIGHT_STATUS_AND_EVALUATION.md)).

## Test

```bash
./mvnw -B verify
```

* Unit tests run without a database or network. External APIs are replaced
  by an in-process HTTP stub (`ingestion/StubHttpServer`) or mocks; no test
  calls OpenSky, OpenWeatherMap, Aviationstack, the ML service or Gemini.
* Spring integration tests (`network/*IntegrationTest`) use H2 with the
  `test` profile (`src/test/resources/application-test.properties`).
* `migration/FlywayMigrationPostgresTest` applies all Flyway migrations to a
  real PostgreSQL and checks the Stage 4, Stage 5, V6 (flight status,
  evaluation) and V7 (evaluation time zone and input reasons, including an
  upgrade from V6 with data) changes. It is skipped unless
  `AEROSYNC_TEST_POSTGRES_URL` is set (optional `AEROSYNC_TEST_POSTGRES_USER`,
  `AEROSYNC_TEST_POSTGRES_PASSWORD`); CI sets it against a throwaway
  container.

| Package | What the tests cover |
|---------|----------------------|
| `ingestion` | OpenSky client (OAuth2 token, timeouts, retries with backoff, 401 renewal, 429 handling, no secret in errors), response parsing, normalization and reject reasons, the pipeline end to end (idempotency, no duplicates, provenance, partial failures, rate limits, credit budgets) |
| `weather` | observation vs forecast, caching, staleness, unavailable source |
| `monitoring` | every detection rule, severity and confidence, deduplication, cooldown, auto-close, "never acts" |
| `datasource` | what each data mode generates, fetches and serves |
| `security`, `service`, `network` | airport scope, JWT, resolution scope, graph and live endpoints per airport, viewer read-only (Stages 3 and 4); `SharedDisruptionIntegrationTest`: the BOM → BLR → DEL scenario over HTTP with independent operator sessions, decisions, conflicts and three live event streams (Stage 5) |
| `propagation`, `events` | two-hop propagation over the dependency graph, slack per dependency type, strongest constraint over several paths, loops, missing and departed flights; proposals per airport, decision propagation and supersession, concurrency, execution, event audiences and replay (Stage 5); `AircraftSwapTest`: swap candidate constraints, network simulation and ranking, re-validation, full rotation exchange, no double execution |
| `flightstatus`, `ingestion` (Aviationstack) | Aviationstack client (request shape, invalid key, rate limit, quota, plan restriction, retries, timeouts, no key in errors), response mapping and time-zone conversion, missing fields, caching, throttling, monthly budget, duplicates, data modes |
| `evaluation` | leakage rules of the pre-departure inputs, provenance, imputation and the reason stored per input, strict model client (no fallback, checked before any provider request), exact flight-instance selection and one prediction per instance, outcome definition (threshold, cancellations, missing labels, re-timed flights), metrics per input group and when they are withheld |
| `network/AircraftSwapRollbackIntegrationTest` | a failing write part-way through a swap leaves nothing changed (real transaction, H2) |
| `graph` | graph builder, dependency rules and traversal (Stage 1) |
