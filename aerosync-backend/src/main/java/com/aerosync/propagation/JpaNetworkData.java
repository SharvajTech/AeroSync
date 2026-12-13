package com.aerosync.propagation;

import com.aerosync.graph.DependencyRecord;
import com.aerosync.model.FlightInstance;
import com.aerosync.repository.FlightDependencyRepository;
import com.aerosync.repository.FlightInstanceRepository;
import com.aerosync.service.OperationalRecordMapper;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@link NetworkData} from {@code flight_instances} and {@code flight_dependencies}. */
@Component
public class JpaNetworkData implements NetworkData {

    private final FlightInstanceRepository flights;
    private final FlightDependencyRepository dependencies;

    public JpaNetworkData(FlightInstanceRepository flights, FlightDependencyRepository dependencies) {
        this.flights = flights;
        this.dependencies = dependencies;
    }

    @Override
    public Map<UUID, NetworkFlight> flights(Collection<UUID> flightIds) {
        Map<UUID, NetworkFlight> result = new HashMap<>();
        if (flightIds.isEmpty()) {
            return result;
        }
        for (FlightInstance instance : flights.findGraphFlightsByIds(flightIds)) {
            result.put(instance.getFlightId(), NetworkFlight.of(instance));
        }
        return result;
    }

    @Override
    public List<DependencyRecord> outgoing(Collection<UUID> flightIds) {
        if (flightIds.isEmpty()) {
            return List.of();
        }
        return dependencies.findActiveOutgoing(flightIds).stream().map(OperationalRecordMapper::toRecord).toList();
    }
}
