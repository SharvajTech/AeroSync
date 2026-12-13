package com.aerosync.evaluation;

import com.aerosync.exception.ExternalServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;

/**
 * Strict client of the deployed delay model for evaluation. Unlike the
 * dashboard's {@code MLService} it has <b>no fallback</b>: when the model
 * does not answer with a valid probability the evaluation is not recorded,
 * because a substitute value would be scored as if the model had said it.
 *
 * <p>The model version is a fingerprint of what the service publishes about
 * the loaded model ({@code GET /models/info}: model type, feature count and
 * feature importances), so predictions of a retrained model are kept apart.
 * The ML service itself is not changed.</p>
 */
public class EvaluationModelClient {

    /** The model's identity at prediction time. */
    public record ModelInfo(String name, String version) {
    }

    /** A validated model answer. */
    public record Prediction(double delayProbability, String modelUsed, Boolean weatherWasLive,
                             Integer liveWeatherScore) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String baseUrl;
    private final Duration timeout;
    private final HttpClient http;

    public EvaluationModelClient(String baseUrl, Duration timeout) {
        this(baseUrl, timeout, HttpClient.newBuilder().connectTimeout(timeout).build());
    }

    public EvaluationModelClient(String baseUrl, Duration timeout, HttpClient http) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.timeout = timeout;
        this.http = http;
    }

    public ModelInfo modelInfo() {
        JsonNode info = call(HttpRequest.newBuilder(URI.create(baseUrl + "/models/info")).timeout(timeout)
                .header("Accept", "application/json").GET().build());
        JsonNode type = info.path("model_type");
        if (!type.isTextual() || type.asText().isBlank()) {
            throw unavailable("The model service did not report its model type");
        }
        String name = type.asText();
        if ("fallback".equalsIgnoreCase(name)) {
            throw unavailable("The model service runs no trained model");
        }
        // Canonical form of the published model description: same model, same version.
        String canonical = name + "|" + info.path("feature_count").asText("") + "|" + info.path("top_features");
        return new ModelInfo(name, name + "@" + sha256(canonical).substring(0, 16));
    }

    public Prediction predict(Map<String, Object> request) {
        String body;
        try {
            body = MAPPER.writeValueAsString(request);
        } catch (IOException ex) {
            throw new IllegalArgumentException("model request is not serializable", ex);
        }
        JsonNode answer = call(HttpRequest.newBuilder(URI.create(baseUrl + "/predict")).timeout(timeout)
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build());
        JsonNode probability = answer.path("delay_probability");
        if (!probability.isNumber() || probability.asDouble() < 0 || probability.asDouble() > 1
                || Double.isNaN(probability.asDouble())) {
            throw unavailable("The model service returned no valid delay probability");
        }
        String modelUsed = answer.path("model_used").isTextual() ? answer.path("model_used").asText() : null;
        if (modelUsed == null || "fallback".equalsIgnoreCase(modelUsed)) {
            throw unavailable("The model service answered without a trained model");
        }
        Boolean weatherWasLive = answer.path("weather_was_live").isBoolean()
                ? answer.path("weather_was_live").asBoolean() : null;
        Integer liveWeather = answer.path("live_weather_score").isInt() ? answer.path("live_weather_score").asInt()
                : null;
        return new Prediction(probability.asDouble(), modelUsed, weatherWasLive, liveWeather);
    }

    private JsonNode call(HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException ex) {
            throw unavailable("The model service did not answer (" + ex.getClass().getSimpleName() + ")");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable("Interrupted while waiting for the model service");
        }
        if (response.statusCode() != 200) {
            throw unavailable("The model service answered HTTP " + response.statusCode());
        }
        try {
            JsonNode node = MAPPER.readTree(response.body());
            if (node == null || !node.isObject()) {
                throw unavailable("The model service answered with something other than a JSON object");
            }
            return node;
        } catch (IOException ex) {
            throw unavailable("The model service answered with invalid JSON");
        }
    }

    private static ExternalServiceException unavailable(String message) {
        return new ExternalServiceException("model_unavailable", message + "; no prediction was recorded", null);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
