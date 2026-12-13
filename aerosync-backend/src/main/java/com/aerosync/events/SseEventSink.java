package com.aerosync.events;

import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;

/** {@link EventSink} on a Spring {@link SseEmitter}. */
public class SseEventSink implements EventSink {

    /** SSE event name of operational events. */
    public static final String EVENT_NAME = "operational-event";

    private final SseEmitter emitter;

    public SseEventSink(SseEmitter emitter) {
        this.emitter = emitter;
    }

    @Override
    public synchronized void send(OperationalEventDto event) throws IOException {
        emitter.send(SseEmitter.event().id(String.valueOf(event.id())).name(EVENT_NAME)
                .data(event, MediaType.APPLICATION_JSON));
    }

    @Override
    public synchronized void control(String name, Map<String, Object> data) throws IOException {
        emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
    }

    @Override
    public synchronized void heartbeat() throws IOException {
        emitter.send(SseEmitter.event().comment("keepalive"));
    }

    @Override
    public void close() {
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // Already closed.
        }
    }
}
