package com.aerosync.propagation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.time.ZoneId;

/** Settings of disruption propagation ({@code aerosync.propagation.*}, see application.properties). */
@Configuration
public class PropagationConfiguration {

    @Bean
    public PropagationSettings propagationSettings(
            @Value("${aerosync.propagation.enabled:true}") boolean enabled,
            @Value("${aerosync.propagation.max-depth:2}") int maxDepth,
            @Value("${aerosync.propagation.horizon-hours:24}") long horizonHours,
            @Value("${aerosync.propagation.max-flights:200}") int maxFlights,
            @Value("${aerosync.propagation.default-turnaround-minutes:35}") int turnaround,
            @Value("${aerosync.propagation.default-crew-connection-minutes:40}") int crewConnection,
            @Value("${aerosync.propagation.default-passenger-connection-minutes:45}") int passengerConnection,
            @Value("${aerosync.propagation.max-connection-hold-minutes:20}") int maxHold,
            @Value("${aerosync.propagation.swap-window-hours:6}") long swapWindowHours,
            @Value("${aerosync.operations.timezone:Asia/Kolkata}") String zone) {
        return new PropagationSettings(enabled, maxDepth, Duration.ofHours(horizonHours), maxFlights, turnaround,
                crewConnection, passengerConnection, maxHold, Duration.ofHours(swapWindowHours), ZoneId.of(zone));
    }
}
