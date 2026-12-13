package com.aerosync.repository;

import com.aerosync.model.DisruptionPropagation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DisruptionPropagationRepository extends JpaRepository<DisruptionPropagation, Long> {

    List<DisruptionPropagation> findByDisruptionIdOrderByHopAscIdAsc(Long disruptionId);

    Optional<DisruptionPropagation> findByDisruptionIdAndFlightId(Long disruptionId, UUID flightId);

    /** Flights already covered by a disruption in one of the given statuses (as origin or downstream). */
    @Query("""
            select distinct p.flightId from DisruptionPropagation p, Disruption d
            where d.id = p.disruptionId and d.status in :statuses and p.flightId in :flightIds
            """)
    List<UUID> findCoveredFlightIds(@Param("flightIds") Collection<UUID> flightIds,
                                    @Param("statuses") Collection<com.aerosync.model.Disruption.DisruptionStatus> statuses);
}
