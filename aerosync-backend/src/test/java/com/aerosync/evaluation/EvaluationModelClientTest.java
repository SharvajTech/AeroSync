package com.aerosync.evaluation;

import com.aerosync.exception.ExternalServiceException;
import com.aerosync.ingestion.StubHttpServer;
import com.aerosync.ingestion.StubHttpServer.Reply;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The strict evaluation client of the ML service: no fallback, validated answers, model fingerprint. */
class EvaluationModelClientTest {

    private static final String INFO = "{\"model_type\":\"stacking_ensemble\",\"feature_count\":19,"
            + "\"top_features\":[{\"feature\":\"weather_score\",\"importance\":0.31}]}";

    private StubHttpServer server;
    private EvaluationModelClient client;

    @BeforeEach
    void start() {
        server = new StubHttpServer();
        client = new EvaluationModelClient(server.url(), Duration.ofSeconds(2));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void sendsTheInputsAndReturnsTheValidatedProbability() {
        server.on("/predict", Reply.of(200, "{\"flight_id\":\"AI101-2026-11-18\",\"delay_probability\":0.734,"
                + "\"predicted_delayed\":true,\"model_used\":\"stacking_ensemble\",\"weather_was_live\":false,"
                + "\"live_weather_score\":null}"));
        EvaluationModelClient.Prediction prediction = client.predict(Map.of("flight_id", "AI101-2026-11-18",
                "departure_hour", 9));
        assertEquals(0.734, prediction.delayProbability(), 1e-9);
        assertEquals("stacking_ensemble", prediction.modelUsed());
        assertEquals(false, prediction.weatherWasLive());
        assertTrue(server.received("/predict").get(0).body().contains("\"departure_hour\":9"));
    }

    @Test
    void noFallbackValueIsEverAccepted() {
        server.on("/predict", Reply.of(200, "{\"delay_probability\":0.5,\"model_used\":\"fallback\"}"));
        assertThrows(ExternalServiceException.class, () -> client.predict(Map.of()));
        server.on("/predict", Reply.of(200, "{\"delay_probability\":1.7,\"model_used\":\"stacking_ensemble\"}"));
        assertThrows(ExternalServiceException.class, () -> client.predict(Map.of()));
        server.on("/predict", Reply.of(200, "{\"model_used\":\"stacking_ensemble\"}"));
        assertThrows(ExternalServiceException.class, () -> client.predict(Map.of()));
        server.on("/predict", Reply.of(500, "{\"detail\":\"boom\"}"));
        ExternalServiceException ex = assertThrows(ExternalServiceException.class, () -> client.predict(Map.of()));
        assertEquals("model_unavailable", ex.code());
        assertTrue(ex.getMessage().contains("no prediction was recorded"));
    }

    @Test
    void anUnreachableServiceIsReportedNotReplaced() {
        EvaluationModelClient offline = new EvaluationModelClient("http://127.0.0.1:9", Duration.ofMillis(500));
        assertThrows(ExternalServiceException.class, () -> offline.predict(Map.of()));
        assertThrows(ExternalServiceException.class, offline::modelInfo);
    }

    @Test
    void theModelVersionFollowsThePublishedModelDescription() {
        server.on("/models/info", Reply.of(200, INFO));
        EvaluationModelClient.ModelInfo first = client.modelInfo();
        assertEquals("stacking_ensemble", first.name());
        assertTrue(first.version().startsWith("stacking_ensemble@"));
        assertEquals(first, client.modelInfo(), "same model, same version");

        server.on("/models/info", Reply.of(200, INFO.replace("0.31", "0.29")));
        assertNotEquals(first.version(), client.modelInfo().version(), "a retrained model gets a new version");

        server.on("/models/info", Reply.of(200, "{\"model_type\":\"fallback\"}"));
        assertThrows(ExternalServiceException.class, client::modelInfo);
    }
}
