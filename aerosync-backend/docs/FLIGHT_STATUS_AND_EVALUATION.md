# Flight status (Aviationstack) and real-world evaluation of the delay model

Two additions on top of Stages 4 and 5:

* **Flight status** from [Aviationstack](https://aviationstack.com): schedule,
  status, scheduled/estimated/actual times and delays of a flight by its IATA
  number. A flight-information source next to OpenSky (aircraft positions);
  it does not replace OpenSky and never changes the operational network.
* **Real-world evaluation** of the deployed delay model: a prediction made
  *before* a real flight departs, compared with the actual departure fetched
  *after* the flight. Stored apart from the model's training data.

## 1. Where things live

| Concern | Code |
|---|---|
| HTTP client, settings, errors, parsing | `ingestion/aviationstack/AviationstackClient`, `AviationstackSettings`, `AviationstackException`, `AviationstackResponseParser`, `AviationstackFlight` |
| Lookup, cache, throttle, budget, storage | `flightstatus/FlightStatusService`, `FlightStatusConfiguration`; entity `model/ExternalFlightStatus` |
| Evaluation | `evaluation/EvaluationService`, `EvaluationFeatureBuilder`, `EvaluationModelClient`, `EvaluationMetrics`, `EvaluationOutcomeJob`, `EvaluationSettings`; entity `model/PredictionEvaluation` |
| API | `controller/FlightStatusController`, `controller/EvaluationController` |
| Schema | Flyway `V6__flight_status_and_prediction_evaluation.sql` (two new tables, nothing existing changed) |
| Status | `status/SystemStatusService` (feed `FLIGHT_STATUS`) |
| Web | `aerosync-web/src/pages/EvaluationPage.tsx` (sidebar: *Model Evaluation*), `src/api/evaluation.ts` |

## 2. Aviationstack client

* `GET https://api.aviationstack.com/v1/flights?access_key=…&flight_iata=AI101&limit=25`
  (`flight_date=YYYY-MM-DD` only for historical lookups, see §4).
* **Key**: `AVIATIONSTACK_API_KEY` in the backend environment, no default. The
  documented `access_key` query parameter carries it over HTTPS; the request
  URL is never logged, no exception or API answer contains it,
  `AviationstackSettings.toString()` prints `(set)`, and log redaction masks
  `access_key=` in any message. The web app never sees it.
* **Fields mapped** (from the documented answer; anything missing stays
  `null`, never guessed): `flight_date`, `flight_status` (`scheduled`,
  `active`, `landed`, `cancelled`, `incident`, `diverted`), `airline.iata`,
  `flight.iata`/`icao`/`number`, for departure and arrival `iata`, `icao`,
  `timezone`, `scheduled`, `estimated`, `actual`, `delay`, and
  `aircraft.registration`/`iata`/`icao24`. `delay` is read as whole minutes
  whether it arrives as a number or as a numeric string (`"35"`); anything
  else (free text, fractions) is dropped with a warning, never guessed.
* **Times**: Aviationstack sends airport-local wall-clock times labelled
  `+00:00`. They are read in the leg's `timezone` and stored as UTC instants
  (`AVIATIONSTACK_TIMESTAMPS_ARE_LOCAL=true`, the default). A time whose leg
  has no valid time zone is not converted (null plus a warning) because its
  instant cannot be known.
* **Errors**: both documented formats (`{"error":{"code":"invalid_access_key",
  "message":…}}` and the older `{"error":{"code":101,"type":…,"info":…}}`),
  also inside HTTP 200 answers:

  | Provider code / HTTP | Kind | Behaviour |
  |---|---|---|
  | `invalid_access_key`, `missing_access_key`, `inactive_user`, 401 | `UNAUTHORIZED` | not retried; no further request for 15 min |
  | `rate_limit_reached`, 429 | `RATE_LIMITED` | not retried; blocked for `Retry-After` (default 60 s) |
  | `usage_limit_reached` | `QUOTA_EXHAUSTED` | blocked until the next calendar month (UTC) |
  | `function_access_restricted`, `https_access_restricted`, 403 | `PLAN_RESTRICTED` | reported; nothing pretends to work |
  | other 4xx | `REJECTED` | reported |
  | timeouts, connection errors, 5xx | `UNAVAILABLE` | retried with exponential backoff (`max-attempts`, default 2) |
  | 200 that is not the documented JSON | `INVALID_RESPONSE` | reported |

  The API answers 503 with a code (`provider_rate_limited`,
  `provider_quota_exhausted`, `provider_budget_exhausted`, `provider_blocked`,
  `provider_unauthorized`, …) and `Retry-After` when known.

## 3. Lookups, cache, budget and storage

`FlightStatusService.lookup(flight, date, allowProviderCall)`:

1. Validates the flight number (`AI101`, `6E2134`; 400 otherwise).
2. Answers from `external_flight_status` when every stored row is fresh: a
   finished flight with its outcome (landed/diverted with an actual
   departure, or cancelled) for good, anything else for `cache-ttl-minutes`
   (default 15).
3. Otherwise asks the provider — only if allowed: data mode `LIVE` or
   `HYBRID` (409 in `SYNTHETIC`), `AVIATIONSTACK_ENABLED` and a key (409
   otherwise), no active block, and the **monthly budget**
   (`AVIATIONSTACK_MONTHLY_REQUEST_BUDGET`, default 100, per calendar month,
   UTC). Every HTTP request, retries included, is first reserved in
   `provider_request_counts` (V8) in its own committed transaction, with a
   conditional `UPDATE … WHERE requests < budget`: the budget holds across
   restarts, concurrent lookups and several backend instances, and a request
   stays counted even if storing its answer fails afterwards. A month without
   a counter row yet (for example right after upgrading) starts from the
   requests recorded in `ingestion_runs`. Requests are serialized per
   instance and at least `min-request-interval-ms` (default 1000) apart.
   Inside that serialization the store is checked again, so concurrent
   lookups of the same flight cost one request: the second is answered from
   what the first stored.
4. Stores every usable record, one row per `(data_source, flight_iata,
   flight_date, departure_iata)` (database unique constraint): a new lookup
   updates the row (`first_retrieved_at` kept, `retrieved_at` set), never
   duplicates it. Records without departure airport or date, of another
   flight number, or repeated in one answer are skipped and counted.
5. Records one `ingestion_runs` row per request (`AVIATIONSTACK` /
   `FLIGHT_STATUS`) with counts, API calls and errors. A failure that blocks
   further requests (rate limit, used-up quota, rejected key) also writes
   `blocked_until=<instant>` into that row, so a restarted backend keeps the
   block (and its reason) instead of spending a request that would fail.
6. Run history: the OpenSky job prunes `ingestion_runs` after 14 days, but
   runs of sources with a monthly budget (Aviationstack) are kept back to the
   start of the month (the budget itself is enforced by
   `provider_request_counts`, which pruning does not touch).

In the API (`GET /api/flight-status?flight=AI101&date=2026-11-18`) operations
roles may cause a provider request; viewers read stored status only. Records
are returned only for flights departing from or arriving at one of the
caller's airports (403 otherwise).

## 4. Plans

Aviationstack's plans differ; nothing assumes more than the free plan
(checked against aviationstack.com's pricing page and FAQ, November 2026):

| Capability | Free plan | Setting |
|---|---|---|
| Real-time `/flights` by `flight_iata` | yes, 100 requests a month, **personal (non-commercial) licence** | always used |
| HTTPS | yes | always used |
| `flight_date` (historical flights) | no (paid plans) | `AVIATIONSTACK_HISTORICAL_ENABLED=false` by default; a date older than yesterday then answers 409 without a request |
| Historical window | about the last 3 months (sliding) | `AVIATIONSTACK_HISTORICAL_WINDOW_DAYS=90`: an older date answers 409 without a request |
| `limit` | up to 100 below the Professional plan | 25 |

apilayer's own listing describes the free plan as "100 total requests";
`AVIATIONSTACK_MONTHLY_REQUEST_BUDGET` (default 100) is the ceiling AeroSync
enforces either way. Using the free plan for a commercial deployment would
need a paid plan; AeroSync cannot check the licence.

With historical lookups off, the outcome of an evaluated flight must be
fetched while the real-time endpoint still returns it (the same or next day);
older pending evaluations become `UNAVAILABLE` with that reason.

## 5. Evaluation workflow

1. **Predict** (`POST /api/evaluation/predictions {"flight_iata":"AI101",
   "flight_date":"2026-11-18","departure_iata":"BOM"}`, operations roles, the
   flight must touch one of the caller's airports). The request names **one
   flight instance**: the web page sends the flight, date and departure
   airport of the record the user selected in the lookup result, never the
   form fields. Checks, cheapest first: data mode/switch/key of the provider,
   then the ML service (`GET /models/info`) — so a model outage spends no
   Aviationstack request — then the lookup. If more than one upcoming
   instance matches what was given (several days, or a multi-leg flight),
   nothing is recorded: 409 `ambiguous_flight` with the options. The
   instance must be `scheduled` with no actual departure and a scheduled
   departure still in the future, otherwise 409 and the model is not asked.
   `GET /api/evaluation/model-scope` lists the airports and aircraft types
   the model can encode, so the page marks other flights before anyone
   tries.
2. **Inputs** (`EvaluationFeatureBuilder`), pre-departure information only:

   | Input | Source | Provenance |
   |---|---|---|
   | `departure_hour`, `day_of_week` (Monday = 0, as in the training data), `month` | scheduled departure in the departure airport's time zone | `SCHEDULE` |
   | `origin_airport`, `destination_airport` | schedule; refused if the model has no encoding for it (it knows BOM, DEL, BLR, HYD, CCU, MAA, AMD, GOI, PNQ) | `SCHEDULE` |
   | `route_distance_km` | great-circle distance of the reference airport coordinates | `REFERENCE_DATA` |
   | `weather_score` | current observation at the origin (WeatherService), else the training median 0; if the ML service replaces it with its own live weather, that value and `ML_SERVICE_LIVE_WEATHER` are recorded | `OBSERVED_WEATHER` / `IMPUTED_TRAINING_MEDIAN` |
   | `aircraft_type` | provider's type if the model knows it, else `A320` | `PROVIDER` / `IMPUTED_DEFAULT` |
   | `crew_duty_hours` 7.5, `historical_delay_rate` 0.30, `aircraft_age` 11, `gate_turnaround_mins` 54 | no real source in AeroSync: medians of `aerosync-ml/data/flight_data.csv` | `IMPUTED_TRAINING_MEDIAN` |

   Every input is stored with a **reason** (`feature_notes`, V7), for
   example "No real crew data: AeroSync has no crew roster or duty-time
   source for real flights; training median 7.5 h used", "No weather
   observation at BOM was available at prediction time; training median 0
   used", "The provider's aircraft type B77W is not one the model was trained
   on (…); fallback A320 used", or the zone the schedule inputs were computed
   in. The page shows value, source, category (observed, provider-sourced,
   reference data, imputed) and reason per input; for predictions recorded
   before V7 it labels its general reason as such.

   **Leakage rule**: the provider's estimated and actual times, its delay
   figure and any status after `scheduled` are never inputs; the database
   refuses a row with `predicted_at >= scheduled_departure`
   (`ck_prediction_evaluations_pre_departure`).
3. **Model** (`EvaluationModelClient`): `POST /predict` of the ML service,
   **without fallback** — if the service is down or answers without a valid
   probability, nothing is recorded (the dashboard's `MLService` fallback
   would otherwise be scored as the model's answer). The model version is a
   fingerprint of `GET /models/info` (model type, feature count, feature
   importances), so predictions of a retrained model are kept apart. The ML
   service, its features, training data and model files are unchanged.
4. **Store**: probability, threshold (0.5), the exact inputs, their
   provenance and reasons, the number of imputed inputs, the departure
   airport's IANA time zone (`departure_timezone`, V7: the provider's, else
   the reference zone), the schedule's source and retrieval time, who
   recorded it. **One prediction per flight instance** (flight, date,
   departure airport): asking again with the same model returns the recorded
   one; with a different model version it is refused (409
   `already_recorded`), so no flight is counted twice. All timestamps stay
   UTC instants; the page shows scheduled, actual and recorded times in the
   departure airport's zone with the zone named, and in UTC (labelled) when
   the zone is unknown — no zone is assumed.
5. **Outcome** (`EvaluationOutcomeJob` every 30 min, or
   `POST /api/evaluation/reconcile`): from 2 h after the scheduled departure,
   at most 5 provider lookups per run (flights sharing a number and date share
   one), within the budget. Then:
   * **actual departure reported** → `LABELLED`:
     `actual_delay_minutes = actual departure − scheduled departure known at
     prediction time` (a later re-timing does not move the yardstick; noted),
     `actual_delayed = actual_delay_minutes ≥ 15`
     (`AEROSYNC_EVALUATION_DELAY_THRESHOLD_MINUTES`). The provider's own delay
     figure is stored for comparison, never used as the label;
   * **cancelled** → `CANCELLED` (no departure delay exists);
   * nothing yet → stays `PENDING`; after 36 h, or when the flight can no
     longer be fetched without historical access → `UNAVAILABLE`.

   The outcome never changes the stored inputs or probability.

## 6. Metrics (`GET /api/evaluation/summary[?model_version=][&inputs=ALL|OBSERVED_ONLY|WITH_IMPUTED]`)

Every count and metric covers only the caller's airports: predictions of
flights departing from or arriving at one of them, like the prediction list.
`POST /api/evaluation/reconcile` likewise only fetches, labels and counts
those flights; the scheduled outcome job covers every airport.

Over `LABELLED` evaluations only (pending, cancelled and unavailable flights
are counted but never enter the confusion matrix or any rate):

* counts always: predictions, labelled, pending, cancelled, unavailable
  (missing labels), confusion matrix at the decision threshold;
* **sample counts per input group**, whatever the filter: all, fully
  observed inputs (no imputed input), with imputed inputs — each with
  predictions, labelled, delayed/on time, waiting, no label. `inputs=`
  restricts the metrics to one group. Today every real-world prediction has
  imputed inputs (four inputs have no real source), so the fully-observed
  group is empty and the summary says why;
* **rates only with at least 30 labelled flights**
  (`AEROSYNC_EVALUATION_MIN_LABELS`): accuracy (shown with the base rate),
  precision, recall, F1 and the Brier score. A rate with a zero denominator
  is `null` ("Undefined"), not 0. `sample_requirement` explains the rule; with
  fewer flights the page says the counts are not evidence of reliability;
* **ROC-AUC** only when both classes are present, each with at least 5
  flights; with one class only it is reported as undefined;
* classification (delayed or not) and regression (minutes) are separate:
  **MAE/RMSE are not applicable** — the model predicts a probability of
  delay, not minutes;
* notes for mixed model versions, imputed inputs and excluded flights.

The summary holds aggregate numbers only; the list of predictions
(`GET /api/evaluation/predictions`) shows only flights at the caller's
airports.

## 7. Configuration

| Property (environment variable) | Default | Meaning |
|---|---|---|
| `aerosync.aviationstack.api-key` (`AVIATIONSTACK_API_KEY`) | — | required for any request |
| `aerosync.aviationstack.enabled` (`AVIATIONSTACK_ENABLED`) | true | master switch |
| `aerosync.aviationstack.base-url` | `https://api.aviationstack.com/v1` | |
| `aerosync.aviationstack.monthly-request-budget` (`AVIATIONSTACK_MONTHLY_REQUEST_BUDGET`) | 100 | requests per calendar month (UTC) |
| `aerosync.aviationstack.min-request-interval-ms` | 1000 | throttle |
| `aerosync.aviationstack.cache-ttl-minutes` | 15 | reuse of a stored unfinished status |
| `aerosync.aviationstack.historical-enabled` (`AVIATIONSTACK_HISTORICAL_ENABLED`) | false | send `flight_date` (paid plans) |
| `aerosync.aviationstack.historical-window-days` (`AVIATIONSTACK_HISTORICAL_WINDOW_DAYS`) | 90 | older dates are refused without a request |
| `aerosync.aviationstack.timestamps-are-local` | true | provider times are airport-local |
| `aerosync.aviationstack.connect-timeout-seconds` / `request-timeout-seconds` / `max-attempts` | 5 / 15 / 2 | |
| `aerosync.evaluation.enabled` (`AEROSYNC_EVALUATION_ENABLED`) | true | |
| `aerosync.evaluation.delay-threshold-minutes` | 15 | delayed from this many minutes |
| `aerosync.evaluation.min-labels-for-metrics` / `min-per-class-for-auc` | 30 / 5 | when rates and AUC are shown |
| `aerosync.evaluation.outcome-delay-minutes` / `outcome-give-up-hours` | 120 / 36 | |
| `aerosync.evaluation.outcome-check-ms` / `max-lookups-per-cycle` | 1800000 / 5 | background outcome checks |
| `aerosync.evaluation.model-airports` / `model-aircraft-types` | the ML service's encodings | |

## 8. Limitations

* The delay model was trained on a **synthetic** dataset with a synthetic
  label; four of its inputs have no real source and are imputed for every
  real flight. The evaluation measures that model under those conditions —
  it does not validate it for operational use, and a handful of flights says
  nothing (hence the minimum sample sizes).
* The free Aviationstack plan's ~100 requests a month allow only a small
  number of evaluated flights (one request to predict, at least one for the
  outcome).
* The real-time endpoint may not return a flight once the day is over:
  without a plan with historical access, outcomes must be collected on the
  day.
* The model can encode nine airports only; other flights are refused rather
  than mis-encoded.
* Blocks (rate limit, quota, rejected key) and the monthly budget are read
  from the database and survive restarts. Several backend instances share
  the budget, which none can exceed, but each serializes only its own
  requests and keeps its own throttle, so two instances could still both
  spend a request on the same flight at once.
* The page compares the scheduled departure with the browser's clock to
  decide what can still be recorded; the backend checks again with its own
  clock and refuses anything after departure.

## 9. Tests

* `ingestion/AviationstackClientTest` (local HTTP stub): request shape,
  invalid key, error inside a 200, rate limit with and without
  `Retry-After`, plan restriction, retries with backoff, timeout, malformed
  answer, the key in no error or setting string.
* `ingestion/AviationstackResponseParserTest`: mapping, local times to UTC
  (Mumbai, London and New York, winter and summer time), missing fields,
  missing or invalid time zones, malformed entries, delays sent as numeric
  strings, both error formats.
* `flightstatus/FlightStatusServiceTest`: data modes, no key, invalid flight
  numbers, cache and staleness, finished flights, upsert without duplicates,
  viewers, throttle, monthly budget across months, rate limit, quota,
  invalid key, historical plans and the 90-day window, date filtering,
  status without the key, concurrent lookups costing one request, blocks
  surviving a restart, pruning that keeps this month's budget.
* `evaluation/*Test`: leakage rules, provenance and the reason stored for
  each input, strict model client, the workflow end to end (idempotency,
  access, after-departure refusal, model down before any provider request,
  ambiguous instances and the chosen one recorded, multi-leg flights, one
  prediction per flight instance across model versions, time zone stored,
  live weather, outcome definition and threshold, cancellations, missing
  labels, re-timed flights, provider failures, data modes), metrics (input
  groups and filter, AUC only with both classes, unlabelled flights never in
  the confusion matrix, the minimum-sample explanation).
* `network/LiveDataAndMonitoringIntegrationTest` (Spring/H2): the new feed in
  `/api/system/status`, authentication and roles of the new endpoints, and
  that `SYNTHETIC` mode makes no external request.
* `migration/FlywayMigrationPostgresTest`: V6 constraints, V7 columns, and an
  upgrade from V6 with data (time zone backfilled from the stored status,
  timestamps unchanged) on PostgreSQL.
* Web (Vitest): evaluation page views and helpers (withheld metrics,
  unreported values, viewer controls, scope note), the lookup reducer (the
  exact sequence AI101 → "not a flight" → Look up, cleared errors and
  messages, ignored duplicate submits and late answers), exact record
  selection (several dates, multi-leg, form date changed, already recorded,
  passed departure, airports the model cannot encode), time zones
  (London/New York in winter and summer, Kolkata, unknown → UTC), input
  details and reasons, and ML vs Aviationstack outage messages.
