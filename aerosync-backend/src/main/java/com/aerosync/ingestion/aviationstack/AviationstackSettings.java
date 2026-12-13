package com.aerosync.ingestion.aviationstack;

import java.time.Duration;

/**
 * Configuration of the Aviationstack flight-status client
 * ({@code aerosync.aviationstack.*}). The API key comes from the backend
 * environment variable {@code AVIATIONSTACK_API_KEY} only; it has no default,
 * is never logged, and {@link #toString()} does not print it.
 *
 * @param enabled               master switch (the key must also be set)
 * @param baseUrl               API root, {@code https://api.aviationstack.com/v1}
 * @param monthlyRequestBudget  requests per calendar month (UTC) AeroSync may make; the free plan allows about 100
 * @param minRequestInterval    minimum time between two requests (throttle)
 * @param cacheTtl              how long a stored status of a flight that is not finished is reused
 * @param historicalEnabled     send {@code flight_date} for past dates (needs a paid plan; off by default)
 * @param historicalWindowDays  how far back historical flights can be asked for (Aviationstack keeps about three
 *                              months); older dates are refused without a request
 * @param timestampsAreLocal    the provider's times are airport-local wall-clock times labelled {@code +00:00}
 *                              and are converted with each leg's time zone
 */
public record AviationstackSettings(boolean enabled, String baseUrl, String apiKey, Duration connectTimeout,
                                    Duration requestTimeout, int maxAttempts, Duration initialBackoff,
                                    Duration maxBackoff, int monthlyRequestBudget, Duration minRequestInterval,
                                    Duration cacheTtl, boolean historicalEnabled, boolean timestampsAreLocal,
                                    int historicalWindowDays) {

    public static final String DEFAULT_BASE_URL = "https://api.aviationstack.com/v1";
    /** Aviationstack's documented historical window: about the last three months. */
    public static final int DEFAULT_HISTORICAL_WINDOW_DAYS = 90;

    /** Settings with the default historical window. */
    public AviationstackSettings(boolean enabled, String baseUrl, String apiKey, Duration connectTimeout,
                                 Duration requestTimeout, int maxAttempts, Duration initialBackoff,
                                 Duration maxBackoff, int monthlyRequestBudget, Duration minRequestInterval,
                                 Duration cacheTtl, boolean historicalEnabled, boolean timestampsAreLocal) {
        this(enabled, baseUrl, apiKey, connectTimeout, requestTimeout, maxAttempts, initialBackoff, maxBackoff,
                monthlyRequestBudget, minRequestInterval, cacheTtl, historicalEnabled, timestampsAreLocal,
                DEFAULT_HISTORICAL_WINDOW_DAYS);
    }

    public AviationstackSettings {
        baseUrl = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : stripTrailingSlash(baseUrl.trim());
        apiKey = apiKey == null ? "" : apiKey.trim();
        requireHttpUrl(baseUrl);
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("aerosync.aviationstack.max-attempts must be at least 1");
        }
        if (historicalWindowDays < 1) {
            throw new IllegalArgumentException("aerosync.aviationstack.historical-window-days must be at least 1");
        }
        if (monthlyRequestBudget < 0) {
            throw new IllegalArgumentException("aerosync.aviationstack.monthly-request-budget must not be negative");
        }
    }

    /** A key is set (the client is usable when also {@link #enabled}). */
    public boolean configured() {
        return !apiKey.isEmpty();
    }

    public boolean active() {
        return enabled && configured();
    }

    // Checked here so a bad URL never reaches URI.create at request time, whose message would carry the key.
    private static void requireHttpUrl(String url) {
        java.net.URI uri;
        try {
            uri = new java.net.URI(url);
        } catch (java.net.URISyntaxException ex) {
            uri = null;
        }
        if (uri == null || uri.getHost() == null || uri.getQuery() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("aerosync.aviationstack.base-url must be an http(s) URL without a "
                    + "query, such as " + DEFAULT_BASE_URL);
        }
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** Never prints the key. */
    @Override
    public String toString() {
        return "AviationstackSettings[enabled=" + enabled + ", baseUrl=" + baseUrl + ", apiKey="
                + (configured() ? "(set)" : "(not set)") + ", monthlyRequestBudget=" + monthlyRequestBudget
                + ", historicalEnabled=" + historicalEnabled + "]";
    }
}
