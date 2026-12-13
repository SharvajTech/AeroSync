package com.aerosync.repository;

import com.aerosync.model.ProposalDecision;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ProposalDecisionRepository extends JpaRepository<ProposalDecision, Long> {

    List<ProposalDecision> findByDisruptionIdOrderByIdAsc(Long disruptionId);

    List<ProposalDecision> findByProposalIdOrderByIdAsc(Long proposalId);
}
