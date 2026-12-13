package com.aerosync.ingestion.aviationstack;

import com.aerosync.ingestion.aviationstack.AviationstackException.Kind;
import com.aerosync.ingestion.aviationstack.AviationstackResponseParser.ApiError;
import com.aerosync.security.LogRedaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Optional;

/**
 * Client of the Aviationstack flight-status API
 * ({@code GET https://api.aviationstack.com/v1/flights?access_key=...}).
 *
 * <ul>
 *   <li><b>Key:</b> passed as the documented {@code access_key} query
 *       parameter over HTTPS. The request URL therefore contains the key: it
 *       is never logged, and no exception message contains it.</li>
 *   <li><b>Errors:</b> the provider's error object decides the kind
 *       ({@code invalid_access_key} → unauthorized, {@code usage_limit_reached}
 *       → monthly quota, {@code rate_limit_reached} → rate limit,
 *       {@code function_access_restricted} → plan restriction); without one
 *       the HTTP status does.</li>
 *   <li><b>Transient failures</b> (timeouts, connection errors, 5xx) are
 *       retried with exponential backoff up to {@code maxAttempts}; a rate
 *       limit or quota error is never retried here.</li>
 * </ul>
 * Not a Spring bean itself, so it can be tested against a local HTTP server.
 */
public class AviationstackClient {

    /**
     * Asked before every HTTP request, retries included; false refuses it (nothing is sent). Implementations
     * account for the request before returning true.
     */
    @FunctionalInterface
    public interface RequestPermit {
        boolean acquire();
    }

    /** Waits between attempts; replaced in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** Used when a rate-limit answer carries no usable wait. */
    static final Duration DEFAULT_RATE_LIMIT_WAIT = Duration.ofMinutes(1);
    /** Results per request; plans below Professional allow at most 100. */
    static final int PAGE_LIMIT = 25;

    private static final Logger log = LoggerFactory.getLogger(AviationstackClient.class);

    private final AviationstackSettings settings;
    private final HttpClient http;
    private final Sleeper sleeper;
    private volatile int callsLastOperation;

    public AviationstackClient(AviationstackSettings settings) {
        this(settings, HttpClient.newBuilder().connectTimeout(settings.connectTimeout()).build(),
                duration -> Thread.sleep(duration.toMillis()));
    }

    public AviationstackClient(AviationstackSettings settings, HttpClient http, Sleeper sleeper) {
        this.settings = settings;
        this.http = http;
        this.sleeper = sleeper;
    }

    public AviationstackSettings settings() {
        return settings;
    }

    /** HTTP requests the last call made, including retries. */
    public int callsLastOperation() {
        return callsLastOperation;
    }

    /**
     * Flights with the IATA flight number ({@code flight_iata}).
     *
     * @param flightDate when not null, sent as {@code flight_date} (historical flights: Basic plan and above)
     */
    public AviationstackResponseParser.Flights fetchFlights(String flightIata, LocalDate flightDate) {
        return fetchFlights(flightIata, flightDate, () -> true);
    }

    /** As {@link #fetchFlights(String, LocalDate)}, asking {@code permit} before each request. */
    public AviationstackResponseParser.Flights fetchFlights(String flightIata, LocalDate flightDate,
                                                            RequestPermit permit) {
        if (!settings.configured()) {
            throw new AviationstackException(Kind.UNAUTHORIZED, "No Aviationstack API key is configured "
                    + "(AVIATIONSTACK_API_KEY)", 0, null, null, 0);
        }
        callsLastOperation = 0;
        String query = "flight_iata=" + URLEncoder.encode(flightIata, StandardCharsets.UTF_8)
                + (flightDate == null ? "" : "&flight_date=" + flightDate)
                + "&limit=" + PAGE_LIMIT;
        String body = get("/flights", query, permit);
        try {
            return AviationstackResponseParser.parseFlights(body, settings.timestampsAreLocal());
        } catch (IllegalArgumentException ex) {
            throw new AviationstackException(Kind.INVALID_RESPONSE, "Aviationstack " + ex.getMessage(), 200, null,
                    null, callsLastOperation);
        }
    }

    private String get(String path, String query, RequestPermit permit) {
        // The key is only ever placed in the URI handed to the HTTP client.
        URI uri = URI.create(settings.baseUrl() + path + "?access_key="
                + URLEncoder.encode(settings.apiKey(), StandardCharsets.UTF_8) + "&" + query);
        int attempt = 0;
        while (true) {
            attempt++;
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(settings.requestTimeout())
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            if (!permit.acquire()) {
                throw new AviationstackException(Kind.BUDGET_EXHAUSTED, "The monthly Aviationstack request budget "
                        + "(AVIATIONSTACK_MONTHLY_REQUEST_BUDGET) is used up; the request was not sent", 0, null, null,
                        attempt - 1);
            }
            HttpResponse<String> response;
            try {
                callsLastOperation++;
                response = http.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (IOException ex) {
                if (attempt >= settings.maxAttempts()) {
                    throw new AviationstackException(Kind.UNAVAILABLE, "Aviationstack did not answer after " + attempt
                            + " attempt(s): " + describe(ex), 0, null, null, attempt);
                }
                waitBeforeRetry(attempt, describe(ex));
                continue;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AviationstackException(Kind.UNAVAILABLE, "Aviationstack request interrupted", 0, null, null,
                        attempt);
            }
            int status = response.statusCode();
            Optional<ApiError> error = AviationstackResponseParser.parseError(response.body());
            if (status == 200 && error.isEmpty()) {
                return response.body();
            }
            if (status >= 500 && error.map(e -> !"usage_limit_reached".equals(e.code())).orElse(true)) {
                if (attempt >= settings.maxAttempts()) {
                    throw new AviationstackException(Kind.UNAVAILABLE, "Aviationstack answered HTTP " + status
                            + " after " + attempt + " attempt(s)", status, error.map(ApiError::code).orElse(null),
                            null, attempt);
                }
                waitBeforeRetry(attempt, "HTTP " + status);
                continue;
            }
            throw toException(status, error.orElse(null), response, attempt);
        }
    }

    /** Maps an error answer to a kind; the provider's message is redacted and never contains the URL. */
    static AviationstackException toException(int status, ApiError error, HttpResponse<String> response, int attempts) {
        String code = error == null ? null : error.code();
        String detail = error == null || error.message() == null ? "" : ": " + LogRedaction.redact(
                truncate(error.message(), 200));
        Kind kind = kindOf(code, status);
        Duration retryAfter = null;
        if (kind == Kind.RATE_LIMITED) {
            retryAfter = response == null ? DEFAULT_RATE_LIMIT_WAIT : response.headers().firstValue("Retry-After")
                    .map(AviationstackClient::parseSeconds)
                    .filter(seconds -> seconds > 0)
                    .map(Duration::ofSeconds)
                    .orElse(DEFAULT_RATE_LIMIT_WAIT);
        }
        String message = switch (kind) {
            case UNAUTHORIZED -> "Aviationstack rejected the API key (check AVIATIONSTACK_API_KEY)";
            case QUOTA_EXHAUSTED -> "Aviationstack monthly request allowance is used up";
            case RATE_LIMITED -> "Aviationstack rate limit reached; retry after " + retryAfter.toSeconds() + " s";
            case PLAN_RESTRICTED -> "The Aviationstack subscription plan does not include this request";
            default -> "Aviationstack refused the request (HTTP " + status + ")";
        };
        return new AviationstackException(kind, message + (code == null ? "" : " [" + code + "]") + detail, status,
                code, retryAfter, attempts);
    }

    static Kind kindOf(String code, int status) {
        if (code != null) {
            switch (code) {
                case "invalid_access_key", "missing_access_key", "inactive_user", "101", "102":
                    return Kind.UNAUTHORIZED;
                case "usage_limit_reached", "104":
                    return Kind.QUOTA_EXHAUSTED;
                case "rate_limit_reached", "too_many_requests":
                    return Kind.RATE_LIMITED;
                case "function_access_restricted", "https_access_restricted", "105":
                    return Kind.PLAN_RESTRICTED;
                default:
                    break;
            }
        }
        return switch (status) {
            case 401 -> Kind.UNAUTHORIZED;
            case 403 -> Kind.PLAN_RESTRICTED;
            case 429 -> Kind.RATE_LIMITED;
            case 200 -> Kind.INVALID_RESPONSE;
            default -> status >= 500 ? Kind.UNAVAILABLE : Kind.REJECTED;
        };
    }

    private void waitBeforeRetry(int attempt, String reason) {
        Duration wait = backoff(attempt);
        log.warn("event=aviationstack_retry attempt={} max_attempts={} wait_ms={} reason=\"{}\"",
                attempt, settings.maxAttempts(), wait.toMillis(), reason);
        try {
            sleeper.sleep(wait);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AviationstackException(Kind.UNAVAILABLE, "Aviationstack request interrupted", 0, null, null,
                    attempt);
        }
    }

    /** Wait before attempt {@code failedAttempt + 1}: initial × 2^(failedAttempt-1), capped. */
    Duration backoff(int failedAttempt) {
        long factor = 1L << Math.min(Math.max(failedAttempt - 1, 0), 20);
        Duration wait = settings.initialBackoff().multipliedBy(factor);
        return wait.compareTo(settings.maxBackoff()) > 0 ? settings.maxBackoff() : wait;
    }

    private static Integer parseSeconds(String value) {
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** Exception class and message with anything credential-like (and any URL) removed. */
    private String describe(Exception ex) {
        String message = ex.getMessage();
        if (message != null && !settings.apiKey().isEmpty()) {
            message = message.replace(settings.apiKey(), "[REDACTED]");
        }
        return ex.getClass().getSimpleName() + (message == null ? "" : ": " + LogRedaction.redact(message));
    }
}
