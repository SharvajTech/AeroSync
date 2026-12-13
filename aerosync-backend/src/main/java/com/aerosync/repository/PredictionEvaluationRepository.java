package com.aerosync.repository;

import com.aerosync.model.PredictionEvaluation;
import com.aerosync.model.PredictionEvaluation.OutcomeStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PredictionEvaluationRepository extends JpaRepository<PredictionEvaluation, UUID> {

    Optional<PredictionEvaluation> findByFlightIataAndFlightDateAndDepartureIataAndModelVersion(
            String flightIata, LocalDate flightDate, String departureIata, String modelVersion);

    /** Every prediction recorded for one flight instance (any model version). */
    List<PredictionEvaluation> findByFlightIataAndFlightDateAndDepartureIata(String flightIata, LocalDate flightDate,
                                                                             String departureIata);

    /** Pending outcomes whose flight was scheduled to leave before {@code before}, oldest first. */
    List<PredictionEvaluation> findByOutcomeStatusAndScheduledDepartureBeforeOrderByScheduledDepartureAsc(
            OutcomeStatus outcomeStatus, Instant before);

}
