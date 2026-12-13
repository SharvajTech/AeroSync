package com.aerosync.repository;

import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ResolutionProposalRepository extends JpaRepository<ResolutionProposal, Long> {

    /**
     * The disruption of a proposal, without loading the proposal into the
     * persistence context (so it is read fresh after the disruption lock).
     */
    @Query("select p.disruptionId from ResolutionProposal p where p.id = :id")
    Optional<Long> findDisruptionIdById(@Param("id") Long id);

    List<ResolutionProposal> findByDisruptionIdOrderByIdAsc(Long disruptionId);

    List<ResolutionProposal> findByDisruptionIdAndAirportCodeOrderByIdAsc(Long disruptionId, String airportCode);

    List<ResolutionProposal> findByDisruptionIdInAndStatusIn(Collection<Long> disruptionIds,
                                                             Collection<ProposalStatus> statuses);

    List<ResolutionProposal> findByAirportCodeInAndStatusIn(Collection<String> airports,
                                                            Collection<ProposalStatus> statuses);
}
