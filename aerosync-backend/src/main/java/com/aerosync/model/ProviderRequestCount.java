package com.aerosync.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Requests reserved for a provider in one calendar month (UTC), table {@code provider_request_counts} (V8). Written
 * only through {@link com.aerosync.flightstatus.JdbcProviderRequestBudget}; mapped so that schema generation (tests)
 * creates the same table.
 */
@Entity
@Table(name = "provider_request_counts")
@Getter
@Setter
@NoArgsConstructor
public class ProviderRequestCount {

    @Id
    @Column(name = "counter_key", nullable = false, length = 80)
    private String counterKey;

    @Column(name = "data_source", nullable = false, length = 40)
    private String dataSource;

    @Column(name = "period_start", nullable = false)
    private LocalDate periodStart;

    @Column(name = "requests", nullable = false)
    private int requests;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
