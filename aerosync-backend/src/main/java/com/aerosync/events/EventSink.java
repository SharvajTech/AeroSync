package com.aerosync.events;

import java.io.IOException;
import java.util.Map;

/** One connected client of the real-time stream (Server-Sent Events). */
public interface EventSink {

    /** An operational event; its id is the SSE event id clients resume from. */
    void send(OperationalEventDto event) throws IOException;

    /** A control message: {@code ready} after connecting, {@code resync} when replay is not possible. */
    void control(String name, Map<String, Object> data) throws IOException;

    /** Keeps proxies from closing an idle connection. */
    void heartbeat() throws IOException;

    void close();
}
