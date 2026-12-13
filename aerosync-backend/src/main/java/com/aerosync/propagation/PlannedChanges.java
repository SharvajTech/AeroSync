package com.aerosync.propagation;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Typed access to the JSON {@code planned_changes} of a proposal. */
public final class PlannedChanges {

    private PlannedChanges() {
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> list(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    public static UUID uuid(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value == null) {
            throw new IllegalArgumentException("planned change without " + key);
        }
        return value instanceof UUID id ? id : UUID.fromString(value.toString());
    }

    public static int integer(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            throw new IllegalArgumentException("planned change without " + key);
        }
        return Integer.parseInt(value.toString());
    }

    public static long longValue(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            throw new IllegalArgumentException("planned change without " + key);
        }
        return Long.parseLong(value.toString());
    }
}
