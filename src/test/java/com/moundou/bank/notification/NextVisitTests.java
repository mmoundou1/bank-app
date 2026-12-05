package com.moundou.bank.notification;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fast suite. When the outbox worker's next visit is, decided after each visit (MB-6,
 * CR-19, ADR-016). Pure code: the scheduler gives it what the visit found and the earliest
 * due time left in the table, and it answers with a time, or "wait for the bell". This is
 * the specification for NextVisit.
 */
class NextVisitTests {

    static final Instant NOW = Instant.parse("2026-12-04T20:00:00Z");
    static final int BATCH = 20;

    @Test
    void aFullBatchMeansMoreMayBeDueSoGoAgainNow() {                            // 25 overdue at startup
        assertThat(NextVisit.afterVisit(BATCH, BATCH, Optional.empty(), NOW)).isEqualTo(new NextVisit.At(NOW));
    }

    @Test
    void nothingLeftInTheTrayMeansWaitForTheBell() {                            // scenarios 1 and 2
        assertThat(NextVisit.afterVisit(0, BATCH, Optional.empty(), NOW)).isEqualTo(new NextVisit.OnSignal());
        assertThat(NextVisit.afterVisit(3, BATCH, Optional.empty(), NOW)).isEqualTo(new NextVisit.OnSignal());
    }

    @Test
    void aRetryLaterIsTheNextVisit() {                                          // scenarios 5 and 6
        Instant retry = NOW.plus(Duration.ofMinutes(1));

        assertThat(NextVisit.afterVisit(1, BATCH, Optional.of(retry), NOW)).isEqualTo(new NextVisit.At(retry));
    }

    @Test
    void aReservationRunningOutIsTheNextVisit() {                               // scenario 7
        Instant reservedUntil = NOW.plus(Duration.ofMinutes(10));

        assertThat(NextVisit.afterVisit(0, BATCH, Optional.of(reservedUntil), NOW)).isEqualTo(new NextVisit.At(reservedUntil));
    }

    @Test
    void somethingAlreadyDueMeansGoAgainNowNotInThePast() {
        // A ring for a row the visit just missed, or a slow visit: the earliest due time can
        // be behind us. Waiting "until then" means not waiting.
        assertThat(NextVisit.afterVisit(2, BATCH, Optional.of(NOW.minusSeconds(5)), NOW)).isEqualTo(new NextVisit.At(NOW));
    }

    @Test
    void aVisitThatFailedTriesAgainInAMinute() {                                // the database was unreachable
        assertThat(NextVisit.afterFailure(NOW)).isEqualTo(new NextVisit.At(NOW.plus(Duration.ofMinutes(1))));
    }
}
