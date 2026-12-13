package com.aerosync.exception;

import java.util.Map;

/**
 * A state change was refused because the record changed in the meantime or is
 * in a state that does not allow it (HTTP 409). {@code code} tells clients why:
 * {@code version_conflict}, {@code stale_proposal}, {@code invalid_state} or
 * {@code flight_changed}; {@code details} carries the current state.
 */
public class StateConflictException extends RuntimeException {

    private final String code;
    private final transient Map<String, Object> details;

    public StateConflictException(String code, String message, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public StateConflictException(String code, String message) {
        this(code, message, Map.of());
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }
}
