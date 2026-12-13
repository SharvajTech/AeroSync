package com.aerosync.propagation;

import com.aerosync.graph.DependencyRecord;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read access to the operational network for propagation (database, or in memory in tests). */
public interface NetworkData {

    /** Flights by id; unknown ids are absent from the map. */
    Map<UUID, NetworkFlight> flights(Collection<UUID> flightIds);

    /** Active dependencies whose source is one of the given flights. */
    List<DependencyRecord> outgoing(Collection<UUID> flightIds);
}
