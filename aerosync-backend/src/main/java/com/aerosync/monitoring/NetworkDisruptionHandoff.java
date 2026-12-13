package com.aerosync.monitoring;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * Stage 5: lets the monitor hand disruptions of operational-network flights to
 * the propagation workflow. Root causes (a recorded delay, an unavailable
 * aircraft) are opened as shared disruptions and propagated; the monitor's
 * downstream rules (turnaround, crew rotation, missed connection, cascade)
 * are what propagation already computes, so they are not opened separately,
 * and nothing is opened for a flight an open shared disruption already covers.
 */
public interface NetworkDisruptionHandoff {

    /**
     * False when propagation is switched off ({@code aerosync.propagation.enabled=false}):
     * the monitor then handles network flights as in Stage 4 (one advisory disruption per detection).
     */
    default boolean active() {
        return true;
    }

    /** Network flights already reached by an open shared disruption (as origin or downstream). */
    Set<UUID> coveredFlights(Collection<UUID> flightIds);

    /** True for rules whose detection is a root cause (opened and propagated). */
    boolean isRootRule(String rule);

    /** Opens the detection as a shared disruption; false when it already existed. */
    boolean open(Detection detection);
}
