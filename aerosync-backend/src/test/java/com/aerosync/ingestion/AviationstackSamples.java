package com.aerosync.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Aviationstack {@code /flights} answers in the documented shape, built as
 * maps so a test can leave any field out. Times are written the way the
 * provider sends them: local wall-clock time labelled {@code +00:00}.
 */
public final class AviationstackSamples {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AviationstackSamples() {
    }

    /** A flight entry; {@code null} values are sent as JSON null. */
    public static Map<String, Object> flight(String flightIata, String date, String status, String from, String to,
                                             String scheduledLocal, String actualLocal) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("flight_date", date);
        entry.put("flight_status", status);
        entry.put("departure", leg(from, "VABB", "Asia/Kolkata", scheduledLocal, scheduledLocal, actualLocal, null));
        entry.put("arrival", leg(to, "VIDP", "Asia/Kolkata", null, null, null, null));
        entry.put("airline", map("name", "Air India", "iata", flightIata.substring(0, 2), "icao", "AIC"));
        entry.put("flight", map("number", flightIata.substring(2), "iata", flightIata, "icao", "AIC" + flightIata.substring(2),
                "codeshared", null));
        entry.put("aircraft", null);
        entry.put("live", null);
        return entry;
    }

    public static Map<String, Object> leg(String iata, String icao, String timezone, String scheduled,
                                          String estimated, String actual, Integer delay) {
        Map<String, Object> leg = new LinkedHashMap<>();
        leg.put("airport", iata + " airport");
        leg.put("timezone", timezone);
        leg.put("iata", iata);
        leg.put("icao", icao);
        leg.put("terminal", null);
        leg.put("gate", null);
        leg.put("delay", delay);
        leg.put("scheduled", scheduled == null ? null : scheduled + "+00:00");
        leg.put("estimated", estimated == null ? null : estimated + "+00:00");
        leg.put("actual", actual == null ? null : actual + "+00:00");
        leg.put("estimated_runway", null);
        leg.put("actual_runway", null);
        return leg;
    }

    @SafeVarargs
    public static String answer(Map<String, Object>... flights) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pagination", map("limit", 25, "offset", 0, "count", flights.length, "total", flights.length));
        body.put("data", new ArrayList<>(Arrays.asList(flights)));
        return json(body);
    }

    public static String error(String code, String message) {
        return json(map("error", map("code", code, "message", message)));
    }

    public static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** A modifiable map of alternating keys and values (values may be null). */
    public static Map<String, Object> map(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> departure(Map<String, Object> flight) {
        return (Map<String, Object>) flight.get("departure");
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> arrival(Map<String, Object> flight) {
        return (Map<String, Object>) flight.get("arrival");
    }

    public static List<Object> list(Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }
}
