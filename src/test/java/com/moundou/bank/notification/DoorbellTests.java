package com.moundou.bank.notification;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fast suite. Where the outbox worker waits between visits (MB-6, CR-19, ADR-016): until a
 * known due time, or until a service rings after committing a new alert, whichever comes
 * first. This is the specification for Doorbell.
 *
 * Real threads and short waits (tens of milliseconds): the class exists to make threads
 * wait and wake, so a test without threads would test nothing.
 */
@Timeout(10)   // a broken Doorbell waits for ever: fail instead of hanging the build
class DoorbellTests {

    final Doorbell doorbell = new Doorbell(Clock.systemUTC());

    @AfterEach
    void close() {
        doorbell.close();
    }

    private CompletableFuture<Doorbell.Woken> waitingFor(NextVisit.When when) {
        return CompletableFuture.supplyAsync(() -> doorbell.await(when));
    }

    @Test
    void aWaitWithNoDueTimeEndsWhenTheBellRings() throws Exception {             // scenario 2, then 3
        CompletableFuture<Doorbell.Woken> waiting = waitingFor(new NextVisit.OnSignal());
        Thread.sleep(100);
        assertThat(waiting).as("nothing due: still waiting").isNotDone();

        doorbell.ring();

        assertThat(waiting.get(1, TimeUnit.SECONDS)).isEqualTo(Doorbell.Woken.RUNG);
    }

    @Test
    void aWaitForADueTimeEndsWhenItComes() throws Exception {                   // scenarios 5 to 7
        Instant due = Instant.now().plusMillis(150);

        Doorbell.Woken woken = waitingFor(new NextVisit.At(due)).get(2, TimeUnit.SECONDS);

        assertThat(woken).isEqualTo(Doorbell.Woken.DUE);
        assertThat(Instant.now()).isAfterOrEqualTo(due);
    }

    @Test
    void theBellEndsAWaitForALaterDueTimeEarly() throws Exception {             // a new alert before a retry
        CompletableFuture<Doorbell.Woken> waiting = waitingFor(new NextVisit.At(Instant.now().plus(Duration.ofMinutes(30))));
        Thread.sleep(50);

        doorbell.ring();

        assertThat(waiting.get(1, TimeUnit.SECONDS)).isEqualTo(Doorbell.Woken.RUNG);
    }

    @Test
    void aRingWhileNobodyWaitsIsRememberedNotLost() throws Exception {          // rung during a visit
        // The bell can ring while the worker is busy sending, not waiting. If the ring were
        // forgotten, that alert would wait for the next ring or due time: the lost wake-up.
        doorbell.ring();

        assertThat(waitingFor(new NextVisit.OnSignal()).get(1, TimeUnit.SECONDS)).isEqualTo(Doorbell.Woken.RUNG);
    }

    @Test
    void oneRingWakesOneWaitNotEveryWaitAfterIt() throws Exception {
        doorbell.ring();
        doorbell.await(new NextVisit.OnSignal());

        CompletableFuture<Doorbell.Woken> next = waitingFor(new NextVisit.OnSignal());
        Thread.sleep(100);

        assertThat(next).as("the ring was used up by the first wait").isNotDone();
        doorbell.ring();
        assertThat(next.get(1, TimeUnit.SECONDS)).isEqualTo(Doorbell.Woken.RUNG);
    }

    @Test
    void aDueTimeAlreadyPastDoesNotWait() {                                      // a full batch: go again now
        long started = System.nanoTime();

        assertThat(doorbell.await(new NextVisit.At(Instant.now().minusSeconds(1)))).isEqualTo(Doorbell.Woken.DUE);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(100));
    }

    @Test
    void closingEndsAnyWaitForGood() throws Exception {                          // the application stops
        CompletableFuture<Doorbell.Woken> waiting = waitingFor(new NextVisit.OnSignal());
        Thread.sleep(50);

        doorbell.close();

        assertThat(waiting.get(1, TimeUnit.SECONDS)).isEqualTo(Doorbell.Woken.CLOSED);
        assertThat(doorbell.await(new NextVisit.OnSignal())).as("and every wait after").isEqualTo(Doorbell.Woken.CLOSED);
    }
}
