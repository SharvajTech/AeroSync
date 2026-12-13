package com.aerosync.exception;

import java.time.Duration;

/**
 * An external data provider could not deliver (HTTP 503 with a code such as
 * {@code provider_rate_limited}). The message never contains credentials.
 */
public class ExternalServiceException extends RuntimeException {

    private final String code;
    private final Duration retryAfter;

    public ExternalServiceException(String code, String message, Duration retryAfter) {
        super(message);
        this.code = code;
        this.retryAfter = retryAfter;
    }

    public String code() {
        return code;
    }

    /** When the provider can be asked again; null when unknown. */
    public Duration retryAfter() {
        return retryAfter;
    }
}
