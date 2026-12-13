package com.aerosync.repository;

import com.aerosync.model.ExternalFlightStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ExternalFlightStatusRepository extends JpaRepository<ExternalFlightStatus, UUID> {

    List<ExternalFlightStatus> findByDataSourceAndFlightIataAndFlightDate(String dataSource, String flightIata,
                                                                          LocalDate flightDate);

    List<ExternalFlightStatus> findByDataSourceAndFlightIataAndFlightDateBetween(String dataSource, String flightIata,
                                                                                 LocalDate from, LocalDate to);

    Optional<ExternalFlightStatus> findByDataSourceAndFlightIataAndFlightDateAndDepartureIata(
            String dataSource, String flightIata, LocalDate flightDate, String departureIata);
}
