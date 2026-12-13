package com.aerosync.ingestion.aviationstack;

import java.time.Duration;

/** A failed Aviationstack call. Messages never contain the API key or the request URL. */
public class AviationstackException extends RuntimeException {

    public enum Kind {
        /** The key is missing, wrong or the account is inactive. */
        UNAUTHORIZED,
        /** Too many requests in a short time; {@link #retryAfter()} says how long to wait. */
        RATE_LIMITED,
        /** The plan's monthly request allowance (or AeroSync's own budget) is used up. */
        QUOTA_EXHAUSTED,
        /** The subscription plan does not include this function (for example historical flights). */
        PLAN_RESTRICTED,
        /** The request itself was refused (invalid parameter, unknown function). */
        REJECTED,
        /** Timeouts, connection failures and 5xx answers that persisted through every attempt. */
        UNAVAILABLE,
        /** A 200 answer that is not the documented JSON. */
        INVALID_RESPONSE,
        /** AeroSync's own monthly request budget refused the next request; it was not sent. */
        BUDGET_EXHAUSTED
    }

    private final Kind kind;
    private final int httpStatus;
    private final String apiCode;
    private final Duration retryAfter;
    private final int attempts;

    public AviationstackException(Kind kind, String message, int httpStatus, String apiCode, Duration retryAfter,
                                  int attempts) {
        super(message);
        this.kind = kind;
        this.httpStatus = httpStatus;
        this.apiCode = apiCode;
        this.retryAfter = retryAfter;
        this.attempts = attempts;
    }

    public Kind kind() {
        return kind;
    }

    /** HTTP status of the last answer, or 0 when there was none. */
    public int httpStatus() {
        return httpStatus;
    }

    /** The provider's error code (for example {@code usage_limit_reached}); null when none was given. */
    public String apiCode() {
        return apiCode;
    }

    /** How long to wait before the next request (rate limit); null otherwise. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /** HTTP requests made, including retries. */
    public int attempts() {
        return attempts;
    }
}
