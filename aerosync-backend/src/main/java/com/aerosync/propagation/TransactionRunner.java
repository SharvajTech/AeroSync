package com.aerosync.propagation;

import java.util.function.Supplier;

/**
 * Explicit transaction boundaries for the disruption workflow: the decision
 * itself, the propagation and each airport's proposal generation commit
 * separately, so a failure at one airport never undoes the disruption, a
 * decision or another airport's proposals.
 */
public interface TransactionRunner {

    /** Runs {@code work} in a new transaction (suspending any current one). */
    <T> T inNewTransaction(Supplier<T> work);

    default void inNewTransaction(Runnable work) {
        inNewTransaction(() -> {
            work.run();
            return null;
        });
    }

    /** Runs {@code action} after the current transaction commits (immediately when there is none). */
    void afterCommit(Runnable action);

    /** For tests and the local stand-in: runs work directly. */
    TransactionRunner DIRECT = new TransactionRunner() {
        @Override
        public <T> T inNewTransaction(Supplier<T> work) {
            return work.get();
        }

        @Override
        public void afterCommit(Runnable action) {
            action.run();
        }
    };
}
