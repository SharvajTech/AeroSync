package com.aerosync.flightstatus;

import java.time.LocalDate;
import java.util.OptionalLong;
import java.util.function.LongSupplier;

/**
 * Durable monthly request counter of a provider. Every request is reserved before it is sent, so retries, concurrent
 * lookups, other backend instances and a failure after the request all stay within the budget.
 */
public interface ProviderRequestBudget {

    /**
     * Reserves one request in the month starting {@code periodStart}; the reservation is committed before this
     * returns. False when {@code budget} requests are already reserved.
     *
     * @param usedBeforeCounter requests of that month made before a counter row existed (seeds a new row)
     */
    boolean tryReserve(String dataSource, LocalDate periodStart, int budget, LongSupplier usedBeforeCounter);

    /** Requests reserved in the month, or empty when the month has no counter yet. */
    OptionalLong used(String dataSource, LocalDate periodStart);
}
