package com.aerosync.ingestion.aviationstack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Reads Aviationstack JSON. Tolerant by design: a missing or oddly typed
 * field becomes null (never a guessed value) and an entry that is not an
 * object is dropped and counted.
 *
 * <p>Documented answer of {@code GET /v1/flights}: {@code {"pagination":
 * {...}, "data": [ {"flight_date", "flight_status", "departure": {"airport",
 * "timezone", "iata", "icao", "terminal", "gate", "delay", "scheduled",
 * "estimated", "actual", "estimated_runway", "actual_runway"}, "arrival":
 * {...}, "airline": {"name", "iata", "icao"}, "flight": {"number", "iata",
 * "icao", "codeshared"}, "aircraft": {"registration", "iata", "icao",
 * "icao24"}, "live": {...}} ]}}. Errors come as {@code {"error": {"code",
 * "message"}}} (older answers: {@code {"error": {"code": 101, "type",
 * "info"}}}); both are understood.</p>
 *
 * <p>Times: Aviationstack sends {@code scheduled}/{@code estimated}/{@code
 * actual} as the airport's local wall-clock time with a {@code +00:00}
 * label. With {@code timestampsAreLocal} (the default) the label is ignored
 * and the time is read in the leg's {@code timezone}; a time whose leg has
 * no valid time zone is not converted (null, with a warning), because its
 * UTC instant cannot be known.</p>
 */
public final class AviationstackResponseParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A parsed {@code /flights} answer. */
    public record Flights(List<AviationstackFlight> flights, int malformed, Integer total) {
    }

    /** An error object of the provider. */
    public record ApiError(String code, String message) {
    }

    private AviationstackResponseParser() {
    }

    /** @throws IllegalArgumentException when the body is not an object with a {@code data} array */
    public static Flights parseFlights(String body, boolean timestampsAreLocal) {
        JsonNode root = read(body);
        if (root == null || !root.isObject() || !root.path("data").isArray()) {
            throw new IllegalArgumentException("flights response is not an object with a data array");
        }
        List<AviationstackFlight> flights = new ArrayList<>();
        int malformed = 0;
        for (JsonNode entry : root.path("data")) {
            if (!entry.isObject()) {
                malformed++;
                continue;
            }
            flights.add(toFlight(entry, timestampsAreLocal));
        }
        JsonNode total = root.path("pagination").path("total");
        return new Flights(flights, malformed, total.isInt() ? total.asInt() : null);
    }

    /** The provider's error object, if the body carries one (in any HTTP status). */
    public static Optional<ApiError> parseError(String body) {
        JsonNode root;
        try {
            root = read(body);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        if (root == null || !root.isObject() || !root.path("error").isObject()) {
            return Optional.empty();
        }
        JsonNode error = root.path("error");
        String code;
        JsonNode codeNode = error.path("code");
        if (codeNode.isTextual()) {
            code = codeNode.asText();
        } else if (error.path("type").isTextual()) {
            code = error.path("type").asText();      // older format: numeric code plus a type name
        } else if (codeNode.isNumber()) {
            code = codeNode.asText();
        } else {
            code = null;
        }
        String message = text(error.path("message"));
        if (message == null) {
            message = text(error.path("info"));
        }
        return Optional.of(new ApiError(code == null ? null : code.toLowerCase(Locale.ROOT), message));
    }

    private static AviationstackFlight toFlight(JsonNode entry, boolean timestampsAreLocal) {
        List<String> warnings = new ArrayList<>();
        LocalDate flightDate = null;
        String date = text(entry.path("flight_date"));
        if (date != null) {
            try {
                flightDate = LocalDate.parse(date);
            } catch (DateTimeParseException ex) {
                warnings.add("flight_date is not a date");
            }
        }
        String status = text(entry.path("flight_status"));
        JsonNode airline = entry.path("airline");
        JsonNode flight = entry.path("flight");
        JsonNode aircraft = entry.path("aircraft");
        return new AviationstackFlight(flightDate, status == null ? null : status.toLowerCase(Locale.ROOT),
                upper(airline.path("iata")), text(airline.path("name")),
                upper(flight.path("iata")), upper(flight.path("icao")), text(flight.path("number")),
                leg(entry.path("departure"), "departure", timestampsAreLocal, warnings),
                leg(entry.path("arrival"), "arrival", timestampsAreLocal, warnings),
                upper(aircraft.path("registration")), lowerText(aircraft.path("icao24")), upper(aircraft.path("iata")),
                List.copyOf(warnings));
    }

    private static AviationstackFlight.Leg leg(JsonNode node, String name, boolean timestampsAreLocal,
                                               List<String> warnings) {
        if (!node.isObject()) {
            return null;
        }
        String timezone = text(node.path("timezone"));
        ZoneId zone = null;
        if (timezone != null) {
            try {
                zone = ZoneId.of(timezone);
            } catch (DateTimeException ex) {
                warnings.add(name + ".timezone '" + timezone + "' is not a known time zone");
            }
        }
        Integer delay = minutes(node.path("delay"), name + ".delay", warnings);
        return new AviationstackFlight.Leg(upper(node.path("iata")), upper(node.path("icao")), timezone,
                time(node.path("scheduled"), zone, name + ".scheduled", timestampsAreLocal, warnings),
                time(node.path("estimated"), zone, name + ".estimated", timestampsAreLocal, warnings),
                time(node.path("actual"), zone, name + ".actual", timestampsAreLocal, warnings),
                delay);
    }

    /** Reads one time; null when absent or not convertible (with a warning in the latter case). */
    static Instant time(JsonNode node, ZoneId zone, String field, boolean timestampsAreLocal, List<String> warnings) {
        String value = text(node);
        if (value == null) {
            return null;
        }
        try {
            if (!timestampsAreLocal) {
                return OffsetDateTime.parse(value).toInstant();
            }
            if (zone == null) {
                warnings.add(field + " has no usable time zone; not converted");
                return null;
            }
            // "2026-11-17T09:35:00+00:00": the wall-clock part is local time at the airport.
            String local = value.length() >= 19 ? value.substring(0, 19) : value;
            return LocalDateTime.parse(local).atZone(zone).toInstant();
        } catch (DateTimeParseException ex) {
            warnings.add(field + " is not a date-time");
            return null;
        }
    }

    /** Whole minutes as a number or a numeric string ("97" occurs in Aviationstack answers); anything else is null. */
    static Integer minutes(JsonNode node, String field, List<String> warnings) {
        if (node.isIntegralNumber()) {
            return node.asInt();
        }
        String value = text(node);
        if (value == null) {
            return null;
        }
        if (value.matches("-?\\d{1,5}")) {
            return Integer.valueOf(value);
        }
        warnings.add(field + " is not a number of minutes");
        return null;
    }

    private static JsonNode read(String body) {
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("empty response");
        }
        try {
            return MAPPER.readTree(body);
        } catch (Exception ex) {
            throw new IllegalArgumentException("response is not JSON");
        }
    }

    private static String text(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isValueNode()) {
            return null;
        }
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }

    private static String upper(JsonNode node) {
        String value = text(node);
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static String lowerText(JsonNode node) {
        String value = text(node);
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
}
