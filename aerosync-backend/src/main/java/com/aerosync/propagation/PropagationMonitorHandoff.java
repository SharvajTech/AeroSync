package com.aerosync.propagation;

import com.aerosync.model.Disruption;
import com.aerosync.monitoring.Detection;
import com.aerosync.monitoring.NetworkDisruptionHandoff;
import com.aerosync.monitoring.NetworkRules;
import com.aerosync.propagation.DisruptionWorkflowService.ReportCommand;
import com.aerosync.repository.DisruptionPropagationRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Connects the Stage 4 disruption monitor to propagation (active when
 * {@code aerosync.propagation.enabled=true}): a recorded network delay or an
 * unavailable aircraft becomes a shared disruption that propagates; the
 * monitor's downstream rules are not opened separately.
 */
@Slf4j
@Component
public class PropagationMonitorHandoff implements NetworkDisruptionHandoff {

    private static final Set<String> ROOT_RULES = Set.of(NetworkRules.RULE_FLIGHT_DELAY,
            NetworkRules.RULE_AIRCRAFT_UNAVAILABLE);

    private final DisruptionWorkflowService workflow;
    private final DisruptionPropagationRepository propagations;

    public PropagationMonitorHandoff(DisruptionWorkflowService workflow, DisruptionPropagationRepository propagations) {
        this.workflow = workflow;
        this.propagations = propagations;
    }

    @Override
    public boolean active() {
        return workflow.settings().enabled();
    }

    @Override
    public Set<UUID> coveredFlights(Collection<UUID> flightIds) {
        if (flightIds.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(propagations.findCoveredFlightIds(flightIds, Disruption.OPEN_STATUSES));
    }

    @Override
    public boolean isRootRule(String rule) {
        return ROOT_RULES.contains(rule);
    }

    @Override
    public boolean open(Detection detection) {
        try {
            return workflow.reportDetected(new ReportCommand(detection.flightInstanceId(), detection.type(),
                    Math.max(DisruptionWorkflowService.MIN_DELAY_MINUTES, detection.delayMinutes()),
                    detection.severity(), detection.description(), null), detection.rule(), detection.confidence(),
                    detection.detectionKey()).created();
        } catch (RuntimeException e) {
            log.warn("event=monitor_handoff_failed rule={} reason={}", detection.rule(), e.getClass().getSimpleName());
            return false;
        }
    }
}
