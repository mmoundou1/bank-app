package com.moundou.bank.notification;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * When the outbox worker visits next, decided after each visit (MB-6, CR-19, ADR-016).
 * Pure code: OutboxScheduler gives it what the visit found and the earliest due time left
 * in the tray, and it answers with a time or "wait for the bell". Between visits the worker
 * sends no query at all, so the database can sleep. Specified by NextVisitTests.
 */
final class NextVisit {

    /** After a visit that failed as a whole (the database unreachable): try again then. */
    static final Duration AFTER_FAILURE = Duration.ofMinutes(1);

    /** When to visit: at a time, or when a service rings after committing a new alert. */
    sealed interface When permits At, OnSignal {
    }

    record At(Instant time) implements When {
    }

    record OnSignal() implements When {
    }

    private NextVisit() {
    }

    /**
     * @param claimed  how many alerts the visit claimed
     * @param batch    the most a visit claims; a full batch means more may already be due
     * @param earliest the earliest due time still in the tray: a retry, or a reservation
     *                 running out; empty when every alert is sent, skipped or failed
     */
    static When afterVisit(int claimed, int batch, Optional<Instant> earliest, Instant now) {
        if (claimed >= batch) {
            return new At(now);
        }
        return earliest.<When>map(due -> new At(due.isAfter(now) ? due : now))
                .orElseGet(OnSignal::new);
    }

    static When afterFailure(Instant now) {
        return new At(now.plus(AFTER_FAILURE));
    }
}
