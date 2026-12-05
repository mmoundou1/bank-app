package com.moundou.bank.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Runs the outbox worker in the app's own process, querying the database only when an
 * alert may be due (MB-6, CR-19, ADR-016; Technical Design 7), so that Neon's database can
 * sleep between alerts and stay inside its free allowance (PERF-5, CON-1):
 *
 *   - once at startup, for anything left from before (an overdue alert, a reservation);
 *   - when a service has committed a new alert (AlertQueued, from JdbcOutboxWriter);
 *   - at the next due time it already knows: a retry, or a reservation running out.
 *
 * One thread, "outbox-worker", so visits never overlap. After each visit, NextVisit decides
 * when the next one is, and Doorbell waits for it. The due time and the bell live in this
 * process's memory, which relies on a single application instance (CR-19).
 *
 * Exists only when {@code bank.notification.worker-enabled} is on: on in the app, off in
 * the tests (src/test/resources/application.properties). Replaces the 15-second timer of
 * MB-18, which kept the database awake around the clock.
 */
@Component
@ConditionalOnProperty(name = "bank.notification.worker-enabled", havingValue = "true")
class OutboxScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);

    private final OutboxWorker worker;
    private final NotificationRepository notifications;
    private final Clock clock;
    private final Doorbell doorbell;
    private volatile Thread thread;

    @Autowired
    OutboxScheduler(OutboxWorker worker, NotificationRepository notifications, Clock clock) {
        this(worker, notifications, clock, new Doorbell(clock));
    }

    OutboxScheduler(OutboxWorker worker, NotificationRepository notifications, Clock clock, Doorbell doorbell) {
        this.worker = worker;
        this.notifications = notifications;
        this.clock = clock;
        this.doorbell = doorbell;
    }

    /** A service committed a new alert. Runs on the committing request's thread: it only rings. */
    @EventListener
    void alertQueued(AlertQueued event) {
        doorbell.ring();
    }

    /** One visit, then when the next one is. Package-private for OutboxSchedulerIT. */
    NextVisit.When visit() {
        int claimed = worker.runOnce();
        return NextVisit.afterVisit(claimed, OutboxWorker.BATCH, notifications.nextDueAt(), clock.instant());
    }

    private void run() {
        NextVisit.When next = new NextVisit.At(clock.instant());   // a first visit at startup
        while (doorbell.await(next) != Doorbell.Woken.CLOSED) {
            try {
                next = visit();
            } catch (RuntimeException e) {
                // The visit failed as a whole: the claim or the due-time query could not
                // reach the database. Nothing was sent; try again in a minute.
                log.warn("Outbox visit failed, next try in {}: {}", NextVisit.AFTER_FAILURE, e.getMessage());
                next = NextVisit.afterFailure(clock.instant());
            }
        }
    }

    @Override
    public void start() {
        Thread worker = new Thread(this::run, "outbox-worker");
        worker.setDaemon(true);
        thread = worker;
        worker.start();
    }

    @Override
    public void stop() {
        doorbell.close();
        Thread worker = thread;
        if (worker != null) {
            try {
                // A visit in progress finishes its current sends (each times out in 10 s).
                worker.join(Duration.ofSeconds(30).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        thread = null;
    }

    @Override
    public boolean isRunning() {
        return thread != null;
    }
}
