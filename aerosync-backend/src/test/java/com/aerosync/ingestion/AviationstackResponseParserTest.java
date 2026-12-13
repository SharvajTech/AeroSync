package com.aerosync.ingestion;

import com.aerosync.ingestion.aviationstack.AviationstackFlight;
import com.aerosync.ingestion.aviationstack.AviationstackResponseParser;
import com.aerosync.ingestion.aviationstack.AviationstackResponseParser.ApiError;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

import static com.aerosync.ingestion.AviationstackSamples.answer;
import static com.aerosync.ingestion.AviationstackSamples.arrival;
import static com.aerosync.ingestion.AviationstackSamples.departure;
import static com.aerosync.ingestion.AviationstackSamples.flight;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Mapping of Aviationstack's documented {@code /flights} answer and error objects. */
class AviationstackResponseParserTest {

    @Test
    void mapsTheDocumentedFieldsAndConvertsLocalTimesToUtc() {
        Map<String, Object> entry = flight("AI101", "2026-11-18", "landed", "BOM", "DEL", "2026-11-18T09:35:00",
                "2026-11-18T10:02:00");
        departure(entry).put("delay", 27);
        arrival(entry).put("scheduled", "2026-11-18T11:50:00+00:00");
        arrival(entry).put("actual", "2026-11-18T12:05:00+00:00");
        entry.put("aircraft", AviationstackSamples.map("registration", "vt-exa", "iata", "A320", "icao", "A320",
                "icao24", "800C6D"));

        AviationstackResponseParser.Flights parsed = AviationstackResponseParser.parseFlights(answer(entry), true);

        assertEquals(1, parsed.flights().size());
        assertEquals(1, parsed.total());
        AviationstackFlight f = parsed.flights().get(0);
        assertEquals(LocalDate.parse("2026-11-18"), f.flightDate());
        assertEquals("landed", f.flightStatus());
        assertEquals("AI101", f.flightIata());
        assertEquals("AI", f.airlineIata());
        assertEquals("BOM", f.departure().iata());
        assertEquals("Asia/Kolkata", f.departure().timezone());
        // 09:35 in Mumbai (UTC+05:30) is 04:05 UTC: the "+00:00" label is not trusted.
        assertEquals(Instant.parse("2026-11-18T04:05:00Z"), f.departure().scheduled());
        assertEquals(Instant.parse("2026-11-18T04:32:00Z"), f.departure().actual());
        assertEquals(27, f.departure().delayMinutes());
        assertEquals(Instant.parse("2026-11-18T06:35:00Z"), f.arrival().actual());
        assertEquals("VT-EXA", f.aircraftRegistration());
        assertEquals("800c6d", f.aircraftIcao24());
        assertEquals("A320", f.aircraftIata());
        assertTrue(f.finished());
        assertTrue(f.warnings().isEmpty());
    }

    @Test
    void missingFieldsStayNullAndAreNeverInvented() {
        Map<String, Object> entry = flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null);
        departure(entry).remove("estimated");
        departure(entry).put("delay", null);
        entry.remove("airline");
        entry.remove("aircraft");

        AviationstackFlight f = AviationstackResponseParser.parseFlights(answer(entry), true).flights().get(0);

        assertNull(f.departure().actual());
        assertNull(f.departure().estimated());
        assertNull(f.departure().delayMinutes(), "no delay reported is not a delay of 0");
        assertNull(f.airlineIata());
        assertNull(f.aircraftRegistration());
        assertNull(f.arrival().scheduled());
        assertFalse(f.finished());
    }

    @Test
    void aTimeWithoutAUsableTimeZoneIsNotConverted() {
        Map<String, Object> entry = flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T09:35:00", null);
        departure(entry).put("timezone", null);
        arrival(entry).put("timezone", "Mars/Olympus");
        arrival(entry).put("scheduled", "2026-11-18T11:50:00+00:00");

        AviationstackFlight f = AviationstackResponseParser.parseFlights(answer(entry), true).flights().get(0);

        assertNull(f.departure().scheduled(), "its UTC instant cannot be known");
        assertNull(f.arrival().scheduled());
        assertTrue(f.warnings().stream().anyMatch(w -> w.startsWith("departure.scheduled has no usable time zone")));
        assertTrue(f.warnings().stream().anyMatch(w -> w.contains("Mars/Olympus")));
    }

    @Test
    void utcTimestampsCanBeReadAsSentWhenConfigured() {
        Map<String, Object> entry = flight("AI101", "2026-11-18", "scheduled", "BOM", "DEL", "2026-11-18T04:05:00", null);
        AviationstackFlight f = AviationstackResponseParser.parseFlights(answer(entry), false).flights().get(0);
        assertEquals(Instant.parse("2026-11-18T04:05:00Z"), f.departure().scheduled());
    }

    @Test
    void malformedEntriesAreCountedAndBadValuesDropped() {
        Map<String, Object> entry = flight("AI101", "18/11/2026", "scheduled", "BOM", "DEL", "not-a-time", null);
        String body = "{\"pagination\":{},\"data\":[42, \"x\", " + AviationstackSamples.json(entry) + "]}";

        AviationstackResponseParser.Flights parsed = AviationstackResponseParser.parseFlights(body, true);

        assertEquals(2, parsed.malformed());
        assertEquals(1, parsed.flights().size());
        assertNull(parsed.flights().get(0).flightDate());
        assertNull(parsed.flights().get(0).departure().scheduled());
        assertTrue(parsed.flights().get(0).warnings().contains("flight_date is not a date"));
    }

    @Test
    void localTimesAreConvertedWithEachAirportsOwnZoneIncludingSummerTime() {
        // London in winter (GMT, UTC+0) to New York in winter (EST, UTC-5).
        Map<String, Object> winter = flight("BA117", "2026-11-18", "landed", "LHR", "JFK", "2026-11-18T08:20:00",
                "2026-11-18T08:41:00");
        departure(winter).put("timezone", "Europe/London");
        arrival(winter).put("timezone", "America/New_York");
        arrival(winter).put("scheduled", "2026-11-18T11:30:00+00:00");
        // New York in summer (EDT, UTC-4) to London in summer (BST, UTC+1).
        Map<String, Object> summer = flight("BA178", "2026-07-10", "scheduled", "JFK", "LHR", "2026-07-10T19:00:00",
                null);
        departure(summer).put("timezone", "America/New_York");
        arrival(summer).put("timezone", "Europe/London");
        arrival(summer).put("scheduled", "2026-07-11T07:05:00+00:00");

        AviationstackResponseParser.Flights parsed =
                AviationstackResponseParser.parseFlights(answer(winter, summer), true);

        AviationstackFlight w = parsed.flights().get(0);
        assertEquals(Instant.parse("2026-11-18T08:20:00Z"), w.departure().scheduled(), "GMT equals UTC");
        assertEquals(Instant.parse("2026-11-18T08:41:00Z"), w.departure().actual());
        assertEquals(Instant.parse("2026-11-18T16:30:00Z"), w.arrival().scheduled(), "EST is UTC-5");
        AviationstackFlight s = parsed.flights().get(1);
        assertEquals(Instant.parse("2026-07-10T23:00:00Z"), s.departure().scheduled(), "EDT is UTC-4");
        assertEquals(Instant.parse("2026-07-11T06:05:00Z"), s.arrival().scheduled(), "BST is UTC+1");
        assertTrue(w.warnings().isEmpty() && s.warnings().isEmpty());
    }

    @Test
    void aDelaySentAsANumericStringIsReadAndAnythingElseDropped() {
        Map<String, Object> asText = flight("AI101", "2026-11-18", "active", "BOM", "DEL", "2026-11-18T09:35:00", null);
        departure(asText).put("delay", "35");
        Map<String, Object> garbage = flight("AI102", "2026-11-18", "active", "BOM", "DEL", "2026-11-18T09:35:00", null);
        departure(garbage).put("delay", "35 min");
        Map<String, Object> fraction = flight("AI103", "2026-11-18", "active", "BOM", "DEL", "2026-11-18T09:35:00", null);
        departure(fraction).put("delay", 12.5);

        AviationstackResponseParser.Flights parsed =
                AviationstackResponseParser.parseFlights(answer(asText, garbage, fraction), true);

        assertEquals(35, parsed.flights().get(0).departure().delayMinutes());
        assertTrue(parsed.flights().get(0).warnings().isEmpty());
        assertNull(parsed.flights().get(1).departure().delayMinutes(), "not guessed from free text");
        assertTrue(parsed.flights().get(1).warnings().stream().anyMatch(w -> w.contains("departure.delay")));
        assertNull(parsed.flights().get(2).departure().delayMinutes(), "not rounded");
    }

    @Test
    void anAnswerWithoutADataArrayIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> AviationstackResponseParser.parseFlights("{}", true));
        assertThrows(IllegalArgumentException.class, () -> AviationstackResponseParser.parseFlights("<html>", true));
        assertThrows(IllegalArgumentException.class, () -> AviationstackResponseParser.parseFlights("", true));
    }

    @Test
    void bothDocumentedErrorFormatsAreUnderstood() {
        ApiError current = AviationstackResponseParser.parseError(
                AviationstackSamples.error("invalid_access_key", "You have not supplied a valid API Access Key.")).orElseThrow();
        assertEquals("invalid_access_key", current.code());
        assertEquals("You have not supplied a valid API Access Key.", current.message());

        ApiError legacy = AviationstackResponseParser.parseError(
                "{\"error\":{\"code\":104,\"type\":\"usage_limit_reached\",\"info\":\"Monthly limit reached\"}}")
                .orElseThrow();
        assertEquals("usage_limit_reached", legacy.code());
        assertEquals("Monthly limit reached", legacy.message());

        assertTrue(AviationstackResponseParser.parseError(answer()).isEmpty());
        assertTrue(AviationstackResponseParser.parseError("not json").isEmpty());
    }
}
