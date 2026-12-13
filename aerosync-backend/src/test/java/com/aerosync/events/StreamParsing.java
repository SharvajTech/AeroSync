package com.aerosync.events;

import com.aerosync.security.AirportScope;

/** TEST ONLY: access to the package-private parts of the event stream for tests in other packages. */
public final class StreamParsing {

    private StreamParsing() {
    }

    public static AirportScope narrowed(AirportScope scope, String airports) {
        return EventStreamController.narrowedScope(scope, airports);
    }

    public static Long eventId(String header) {
        return EventStreamController.parseEventId(header);
    }

    public static void heartbeat(EventBroker broker) {
        broker.heartbeat();
    }
}
