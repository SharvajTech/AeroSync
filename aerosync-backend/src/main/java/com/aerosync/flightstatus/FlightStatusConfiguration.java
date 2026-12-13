package com.aerosync.flightstatus;

import com.aerosync.ingestion.aviationstack.AviationstackClient;
import com.aerosync.ingestion.aviationstack.AviationstackSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Wires the Aviationstack client. The key is read from the backend
 * environment ({@code AVIATIONSTACK_API_KEY}) only: no default, never logged,
 * never sent to the browser.
 */
@Configuration
public class FlightStatusConfiguration {

    @Bean
    public AviationstackSettings aviationstackSettings(
            @Value("${aerosync.aviationstack.enabled:true}") boolean enabled,
            @Value("${aerosync.aviationstack.base-url:}") String baseUrl,
            @Value("${aerosync.aviationstack.api-key:}") String apiKey,
            @Value("${aerosync.aviationstack.connect-timeout-seconds:5}") long connectTimeoutSeconds,
            @Value("${aerosync.aviationstack.request-timeout-seconds:15}") long requestTimeoutSeconds,
            @Value("${aerosync.aviationstack.max-attempts:2}") int maxAttempts,
            @Value("${aerosync.aviationstack.retry-backoff-ms:1000}") long retryBackoffMs,
            @Value("${aerosync.aviationstack.retry-max-backoff-ms:5000}") long retryMaxBackoffMs,
            @Value("${aerosync.aviationstack.monthly-request-budget:100}") int monthlyBudget,
            @Value("${aerosync.aviationstack.min-request-interval-ms:1000}") long minRequestIntervalMs,
            @Value("${aerosync.aviationstack.cache-ttl-minutes:15}") long cacheTtlMinutes,
            @Value("${aerosync.aviationstack.historical-enabled:false}") boolean historicalEnabled,
            @Value("${aerosync.aviationstack.timestamps-are-local:true}") boolean timestampsAreLocal,
            @Value("${aerosync.aviationstack.historical-window-days:90}") int historicalWindowDays) {
        return new AviationstackSettings(enabled, baseUrl, apiKey, Duration.ofSeconds(connectTimeoutSeconds),
                Duration.ofSeconds(requestTimeoutSeconds), maxAttempts, Duration.ofMillis(retryBackoffMs),
                Duration.ofMillis(retryMaxBackoffMs), monthlyBudget, Duration.ofMillis(minRequestIntervalMs),
                Duration.ofMinutes(cacheTtlMinutes), historicalEnabled, timestampsAreLocal, historicalWindowDays);
    }

    @Bean
    public AviationstackClient aviationstackClient(AviationstackSettings settings) {
        return new AviationstackClient(settings);
    }
}
