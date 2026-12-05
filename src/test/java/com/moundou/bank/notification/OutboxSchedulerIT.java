package com.moundou.bank.notification;

import com.moundou.bank.ledger.TransactionRepository;
import com.moundou.bank.notification.OutboxWriter.AlertKind;
import com.moundou.bank.support.LedgerFixtures;
import com.moundou.bank.support.MutableClock;
import com.moundou.bank.support.TestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slow suite. The seven scenarios of MB-6 (CR-19, ADR-016): the outbox worker queries the
 * database only when an alert may be due, so that Neon can sleep in between. Each
 * scenario runs one visit with OutboxScheduler.visit() and checks what was sent and when
 * the next visit is; JdbcOutboxWriter's bell is checked against a real transaction. The
 * waiting itself is Doorbell's, tested in DoorbellTests.
 *
 *   1. The app starts with an overdue envelope.            -> sent; then wait for the bell
 *   2. The app starts with an empty tray.                  -> nothing; wait for the bell
 *   3. A loan is recorded: the bell, before or after commit? -> after, never before
 *   4. The bell rang but the save rolled back.             -> it never rings
 *   5. A send fails, retry in 1 minute, nothing else.      -> next visit in 1 minute
 *   6. One envelope due now, one retry in 30 minutes.      -> sent; next visit in 30 minutes
 *   7. The app crashed mid-send; reserved for 10 minutes.  -> nothing yet; visit when it runs out
 */
class OutboxSchedulerIT {

    private static JdbcClient jdbc;

    private LedgerFixtures ledger;
    private MutableClock clock;
    private Instant start;
    private OutboxWorkerIT.FakeGateway gateway;
    private OutboxScheduler scheduler;
    private UUID ama;
    private UUID ben;
    private UUID loan;

    @BeforeAll
    static void migrate() {
        TestDatabase.migrateFromEmpty();
        jdbc = JdbcClient.create(TestDatabase.dataSource());
    }

    @BeforeEach
    void emptyTray() {
        jdbc.sql("TRUNCATE notification, transaction_status_history, transaction, allowed_email, member").update();
        ledger = new LedgerFixtures(jdbc);
        ama = ledger.member("Ama");
        ben = ledger.member("Ben");
        loan = ledger.loan(ama, ben, 1000, LedgerFixtures.USD);
        // Ahead of the database's now(), as in OutboxWorkerIT, so a new row is already due.
        start = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(60);
        clock = new MutableClock(start);
        gateway = new OutboxWorkerIT.FakeGateway();
        NotificationRepository notifications = new NotificationRepository(jdbc);
        OutboxWorker worker = new OutboxWorker(notifications, new TransactionRepository(jdbc),
                OutboxWorkerIT::addressedToRecipient, gateway, clock);
        scheduler = new OutboxScheduler(worker, notifications, clock, new Doorbell(clock));
    }

    @Test
    void scenario1_anOverdueEnvelopeAtStartupIsSentThenTheWorkerWaitsForTheBell() {
        enqueue(AlertKind.PENDING_ALERT);

        NextVisit.When next = scheduler.visit();

        assertThat(gateway.sent).hasSize(1);
        assertThat(next).isEqualTo(new NextVisit.OnSignal());
    }

    @Test
    void scenario2_anEmptyTrayAtStartupMeansNothingToDoUntilTheBell() {
        assertThat(scheduler.visit()).isEqualTo(new NextVisit.OnSignal());
        assertThat(gateway.tried).isEmpty();
    }

    @Test
    void scenario3_theBellRingsAfterTheCommitNeverBefore() {
        List<String> heard = new ArrayList<>();
        // The worker reads on its own connection, so it sees only committed rows: the bell
        // records what a separate connection sees at the moment it rings.
        JdbcClient worker = JdbcClient.create(new DriverManagerDataSource(TestDatabase.jdbcUrl(), TestDatabase.username(), TestDatabase.password()));
        JdbcOutboxWriter outbox = new JdbcOutboxWriter(jdbc, event -> heard.add(
                "rung, the worker sees " + worker.sql("SELECT count(*) FROM notification").query(Integer.class).single()));
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(TestDatabase.dataSource()));

        transaction.executeWithoutResult(status -> {
            outbox.enqueue(loan, ben, AlertKind.PENDING_ALERT);
            heard.add("enqueued");
            // A bell now would send the worker to look before the row is visible to it:
            // it would find nothing, and the alert would wait for the next ring.
            assertThat(heard).as("not inside the transaction").containsExactly("enqueued");
        });

        assertThat(heard).containsExactly("enqueued", "rung, the worker sees 1");
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void scenario4_aSaveThatRolledBackNeverRings() {
        List<Object> heard = new ArrayList<>();
        JdbcOutboxWriter outbox = new JdbcOutboxWriter(jdbc, heard::add);
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(TestDatabase.dataSource()));

        transaction.executeWithoutResult(status -> {
            outbox.enqueue(loan, ben, AlertKind.PENDING_ALERT);
            status.setRollbackOnly();
        });

        assertThat(heard).isEmpty();
        assertThat(rows()).isZero();
    }

    @Test
    void outsideAnyTransactionTheBellRingsAtOnce() {
        // Every service writes its alert inside a transaction; this is only the fallback,
        // so that an alert written some other way is never left without a ring.
        List<Object> heard = new ArrayList<>();

        new JdbcOutboxWriter(jdbc, heard::add).enqueue(loan, ben, AlertKind.PENDING_ALERT);

        assertThat(heard).singleElement().isInstanceOf(AlertQueued.class);
    }

    @Test
    void scenario5_aFailedSendWithNothingElseMeansTheNextVisitIsItsRetry() {
        enqueue(AlertKind.PENDING_ALERT);
        gateway.failNext(1);

        NextVisit.When next = scheduler.visit();

        assertThat(next).isEqualTo(new NextVisit.At(start.plus(Duration.ofMinutes(1))));
        clock.set(start.plus(Duration.ofMinutes(1)));
        assertThat(scheduler.visit()).isEqualTo(new NextVisit.OnSignal());
        assertThat(gateway.sent).hasSize(1);
    }

    @Test
    void scenario6_oneSentNowAndTheOtherVisitedWhenItsRetryIsDue() {
        enqueue(AlertKind.PENDING_ALERT);
        UUID later = enqueue(AlertKind.SETTLEMENT_ALERT);
        jdbc.sql("UPDATE notification SET next_attempt_at = :at, attempts = 1 WHERE notification_id = :id")
                .param("at", utc(start.plus(Duration.ofMinutes(30)))).param("id", later).update();

        NextVisit.When next = scheduler.visit();

        assertThat(gateway.sent).hasSize(1);
        assertThat(next).isEqualTo(new NextVisit.At(start.plus(Duration.ofMinutes(30))));
    }

    @Test
    void scenario7_anEnvelopeStillReservedAfterACrashIsVisitedWhenItsReservationRunsOut() {
        // The app claimed it (one attempt, reserved for 10 minutes), then died mid-send.
        UUID reserved = enqueue(AlertKind.PENDING_ALERT);
        jdbc.sql("UPDATE notification SET next_attempt_at = :at, attempts = 1 WHERE notification_id = :id")
                .param("at", utc(start.plus(Duration.ofMinutes(10)))).param("id", reserved).update();

        NextVisit.When afterRestart = scheduler.visit();

        assertThat(gateway.tried).as("not while it is still reserved").isEmpty();
        assertThat(afterRestart).isEqualTo(new NextVisit.At(start.plus(Duration.ofMinutes(10))));

        clock.set(start.plus(Duration.ofMinutes(10)));
        assertThat(scheduler.visit()).isEqualTo(new NextVisit.OnSignal());
        assertThat(gateway.sent).as("possibly twice, never lost").hasSize(1);
    }

    @Test
    void aFullBatchMeansAnotherVisitStraightAway() {                            // 25 overdue at startup
        for (int i = 0; i < 25; i++) {
            enqueue(AlertKind.PENDING_ALERT);
        }

        assertThat(scheduler.visit()).isEqualTo(new NextVisit.At(start));
        assertThat(scheduler.visit()).isEqualTo(new NextVisit.OnSignal());
        assertThat(gateway.sent).hasSize(25);
    }

    @Test
    void sentSkippedAndFailedAlertsAreNeverDueAgain() {
        UUID sent = enqueue(AlertKind.PENDING_ALERT);
        UUID failed = enqueue(AlertKind.SETTLEMENT_ALERT);
        UUID skipped = enqueue(AlertKind.CANCELLATION_ALERT);
        jdbc.sql("UPDATE notification SET state = 'sent', sent_at = now() WHERE notification_id = :id").param("id", sent).update();
        jdbc.sql("UPDATE notification SET state = 'failed' WHERE notification_id = :id").param("id", failed).update();
        jdbc.sql("UPDATE notification SET state = 'skipped' WHERE notification_id = :id").param("id", skipped).update();

        assertThat(new NotificationRepository(jdbc).nextDueAt()).isEmpty();
    }

    private UUID enqueue(AlertKind kind) {
        new JdbcOutboxWriter(jdbc, event -> { }).enqueue(loan, ben, kind);
        return jdbc.sql("SELECT notification_id FROM notification ORDER BY created_at DESC, notification_id LIMIT 1")
                .query(UUID.class).single();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static int rows() {
        return jdbc.sql("SELECT count(*) FROM notification").query(Integer.class).single();
    }
}
