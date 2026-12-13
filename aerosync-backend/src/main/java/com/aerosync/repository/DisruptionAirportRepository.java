package com.aerosync.repository;

import com.aerosync.model.DisruptionAirport;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface DisruptionAirportRepository extends JpaRepository<DisruptionAirport, Long> {

    List<DisruptionAirport> findByDisruptionIdOrderByHopAscAirportCodeAsc(Long disruptionId);

    Optional<DisruptionAirport> findByDisruptionIdAndAirportCode(Long disruptionId, String airportCode);

    List<DisruptionAirport> findByDisruptionIdIn(Collection<Long> disruptionIds);

    /** Disruptions that reached any of the given airports. */
    @Query("select distinct a.disruptionId from DisruptionAirport a where a.airportCode in :airports")
    List<Long> findDisruptionIdsByAirportCodeIn(@Param("airports") Collection<String> airports);
}
