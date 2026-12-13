package com.aerosync.events;

/** Told after a transaction with new events commits, so delivery does not wait for the next poll. */
@FunctionalInterface
public interface EventWakeup {
    void wake();
}
