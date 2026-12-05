package com.moundou.bank.notification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Where the outbox worker waits between visits (MB-6, ADR-016): until the next due time it
 * knows, or until a service rings after committing a new alert, whichever comes first.
 * Specified by DoorbellTests.
 *
 * A ring is remembered until a wait uses it. The bell can ring while the worker is busy
 * sending; if that ring were lost, the new alert would sit in the tray until the next ring
 * or due time (the "lost wake-up"). One ring ends one wait.
 *
 * All state is guarded by this object's monitor: {@code synchronized} methods, with
 * {@code wait} and {@code notifyAll}, so a ring from a request thread and the worker's
 * wait never miss each other.
 */
final class Doorbell {

    enum Woken { RUNG, DUE, CLOSED }

    private final Clock clock;
    private boolean rung;
    private boolean closed;

    Doorbell(Clock clock) {
        this.clock = clock;
    }

    /** Called from any thread, typically after a commit. */
    synchronized void ring() {
        rung = true;
        notifyAll();
    }

    /** Ends every wait, now and later: the application is stopping. */
    synchronized void close() {
        closed = true;
        notifyAll();
    }

    /** Waits until {@code when} or a ring, whichever is first; a remembered ring ends it at once. */
    synchronized Woken await(NextVisit.When when) {
        while (true) {
            if (closed) {
                return Woken.CLOSED;
            }
            if (rung) {
                rung = false;
                return Woken.RUNG;
            }
            long millis;
            if (when instanceof NextVisit.At at) {
                Instant now = clock.instant();
                if (!now.isBefore(at.time())) {
                    return Woken.DUE;
                }
                millis = Math.max(1, Duration.between(now, at.time()).toMillis());
            } else {
                millis = 0;                                    // 0: wait until notified
            }
            try {
                wait(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Woken.CLOSED;
            }
        }
    }
}
