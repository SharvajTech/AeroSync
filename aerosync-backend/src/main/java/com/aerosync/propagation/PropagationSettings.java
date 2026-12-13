package com.aerosync.propagation;

import java.time.Duration;
import java.time.ZoneId;

/**
 * Settings of disruption propagation and the network resolution engine
 * ({@code aerosync.propagation.*}).
 *
 * @param maxDepth                     dependency hops followed from the disrupted flight (0..4, default 2)
 * @param horizon                      only flights departing within this time after the disrupted flight
 * @param maxFlights                   safety cap on reached flights
 * @param defaultTurnaroundMinutes     aircraft turnaround when a rotation has no minimum recorded
 * @param defaultCrewConnectionMinutes crew connection time when none is recorded
 * @param defaultPassengerConnectionMinutes passenger connection time when none is recorded
 * @param maxConnectionHoldMinutes     longest hold proposed to protect a connection
 * @param swapWindow                   how much later a swap partner may depart
 * @param zone                         operations time zone for proposal texts
 */
public record PropagationSettings(boolean enabled, int maxDepth, Duration horizon, int maxFlights,
                                  int defaultTurnaroundMinutes, int defaultCrewConnectionMinutes,
                                  int defaultPassengerConnectionMinutes, int maxConnectionHoldMinutes,
                                  Duration swapWindow, ZoneId zone) {

    public static final int MAX_SUPPORTED_DEPTH = 4;

    public PropagationSettings {
        if (maxDepth < 0 || maxDepth > MAX_SUPPORTED_DEPTH) {
            throw new IllegalArgumentException("aerosync.propagation.max-depth must be between 0 and "
                    + MAX_SUPPORTED_DEPTH + " (got " + maxDepth + ")");
        }
        if (horizon == null || horizon.isNegative() || horizon.isZero()) {
            throw new IllegalArgumentException("aerosync.propagation.horizon-hours must be positive");
        }
        if (maxFlights < 1) {
            throw new IllegalArgumentException("aerosync.propagation.max-flights must be at least 1");
        }
        if (swapWindow == null || swapWindow.isNegative() || swapWindow.isZero()) {
            throw new IllegalArgumentException("aerosync.propagation.swap-window-hours must be positive");
        }
        zone = zone == null ? ZoneId.of("UTC") : zone;
    }

    public static PropagationSettings defaults() {
        return new PropagationSettings(true, 2, Duration.ofHours(24), 200, 35, 40, 45, 20,
                Duration.ofHours(6), ZoneId.of("Asia/Kolkata"));
    }

    public PropagationSettings withMaxDepth(int depth) {
        return new PropagationSettings(enabled, depth, horizon, maxFlights, defaultTurnaroundMinutes,
                defaultCrewConnectionMinutes, defaultPassengerConnectionMinutes, maxConnectionHoldMinutes,
                swapWindow, zone);
    }
}
