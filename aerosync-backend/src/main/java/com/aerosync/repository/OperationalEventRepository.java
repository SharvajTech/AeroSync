package com.aerosync.repository;

import com.aerosync.model.OperationalEvent;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface OperationalEventRepository extends JpaRepository<OperationalEvent, Long> {

    /** Events after {@code afterId}, oldest first (delivery and replay; filtered by audience in memory). */
    List<OperationalEvent> findTop500ByIdGreaterThanOrderByIdAsc(Long afterId);

    /** Activity visible to the given airports, newest first. */
    @Query(value = """
            select distinct e from OperationalEvent e join e.audience a
            where a in :airports
            order by e.id desc
            """,
            countQuery = """
            select count(distinct e) from OperationalEvent e join e.audience a
            where a in :airports
            """)
    Page<OperationalEvent> findVisible(@Param("airports") Collection<String> airports, Pageable pageable);

    /** Activity of one disruption visible to the given airports, newest first. */
    @Query(value = """
            select distinct e from OperationalEvent e join e.audience a
            where e.disruptionId = :disruptionId and a in :airports
            order by e.id desc
            """,
            countQuery = """
            select count(distinct e) from OperationalEvent e join e.audience a
            where e.disruptionId = :disruptionId and a in :airports
            """)
    Page<OperationalEvent> findVisibleForDisruption(@Param("disruptionId") Long disruptionId,
                                                    @Param("airports") Collection<String> airports,
                                                    Pageable pageable);

    @Query("select coalesce(max(e.id), 0) from OperationalEvent e")
    long findMaxId();
}
