package com.moundou.bank.ledger;

import com.moundou.bank.NotPermittedException;
import com.moundou.bank.identity.MemberDirectory;
import com.moundou.bank.ledger.DashboardService.CurrencyGroup;
import com.moundou.bank.ledger.DashboardService.Home;
import com.moundou.bank.ledger.DashboardService.HomeLoan;
import com.moundou.bank.ledger.DashboardService.Net;
import com.moundou.bank.ledger.DashboardService.PersonLine;
import com.moundou.bank.ledger.DashboardService.PersonRecord;
import com.moundou.bank.ledger.DashboardService.PersonScreen;
import com.moundou.bank.notification.OutboxWriter;
import com.moundou.bank.support.LedgerFixtures;
import com.moundou.bank.support.MutableClock;
import com.moundou.bank.support.TestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionException;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.moundou.bank.support.LedgerFixtures.EUR;
import static com.moundou.bank.support.LedgerFixtures.USD;
import static com.moundou.bank.support.LedgerFixtures.XAF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Slow suite. DashboardService on real rows (MB-15, MB-17): Home, People and the person
 * screen, as the Dashboard feature page (30572588) describes them in sections 6 to 8.
 * This is the specification for DashboardService: when every test passes, the service
 * is right.
 *
 * Degraded mode (7.6) runs a second service on a connection to a port where nothing
 * listens: a real failure to reach the database, with no Docker and no mocks. It shares
 * the cache with the live service, as the one application instance does (8.5).
 *
 * The service is built by hand, as Spring would build it:
 *
 *   new DashboardService(BalanceQueries, DualConfirmationService, MemberDirectory,
 *                        NetPositionCache, PlatformTransactionManager)
 *
 * The transaction manager is how the service opens its one REPEATABLE READ snapshot per
 * screen, inside home's own try (the trap: a @Transactional home would fail before
 * its first line when the database is down).
 */
class DashboardServiceIT {

    static final Instant NOW = Instant.parse("2026-11-30T16:00:00Z");

    /** Looking changes nothing (Dashboard.Net-4): no screen may ever queue an alert. */
    static final OutboxWriter NO_ALERTS = (transactionId, recipientId, kind) -> {
        throw new AssertionError("a dashboard screen queued an alert");
    };

    private static JdbcClient jdbc;
    private LedgerFixtures ledger;
    private NetPositionCache cache;
    private DashboardService service;
    /** The same application, with the database unreachable. */
    private DashboardService offline;

    private UUID ama, ben, chloe, dan, eve, frank, gina;

    @BeforeAll
    static void migrate() {
        TestDatabase.migrateFromEmpty();
        jdbc = JdbcClient.create(TestDatabase.dataSource());
    }

    @BeforeEach
    void freshLedger() {
        jdbc.sql("TRUNCATE notification, transaction_status_history, transaction, allowed_email, member").update();
        ledger = new LedgerFixtures(jdbc);
        cache = new NetPositionCache();
        service = serviceOn(TestDatabase.dataSource(), cache);
        offline = serviceOn(new DriverManagerDataSource("jdbc:postgresql://localhost:1/unreachable"), cache);
        ama = ledger.member("Ama");
        ben = ledger.member("Ben");
        chloe = ledger.member("Chloé");
        dan = ledger.member("Dan");
        eve = ledger.member("Eve");
        frank = ledger.member("Frank");
        gina = ledger.member("Gina");
    }

    private static DashboardService serviceOn(DataSource dataSource, NetPositionCache cache) {
        JdbcClient client = JdbcClient.create(dataSource);
        MemberDirectory members = new MemberDirectory(client);
        DualConfirmationService approvals = new DualConfirmationService(
                new TransactionRepository(client), members, new MutableClock(NOW), NO_ALERTS);
        return new DashboardService(new BalanceQueries(client), approvals, members, cache,
                new DataSourceTransactionManager(dataSource));
    }

    // ---- Home ---------------------------------------------------------------------

    @Nested
    class HomeScreen {

        @Test
        void amasHomeInExample1() {                                                // H1, T-Net-1c
            Example1 e = example1();

            Home home = service.home(ama);

            assertThat(home.net()).isEqualTo(new Net.Live(List.of(
                    new NetLine(EUR, -1_500), new NetLine(USD, 3_000), new NetLine(XAF, 10_000))));
            assertThat(home.displayName()).contains("Ama");
            assertThat(home.queue()).hasValueSatisfying(queue -> {
                assertThat(queue.toDecide()).isEmpty();
                assertThat(queue.waiting()).extracting(LedgerTransaction::id).containsExactly(e.pending5());
            });
            assertThat(home.loans()).hasValueSatisfying(loans -> assertThat(loans)
                    .extracting(l -> l.loan().transactionId(), HomeLoan::action)
                    .containsExactly(
                            tuple(e.borrowedFromDan(), LoanAction.REPAY),
                            tuple(e.lentBen50(), LoanAction.NONE),
                            tuple(e.borrowedFromBen20(), LoanAction.REPAY),
                            tuple(e.lentChloe(), LoanAction.NONE)));
        }

        @Test
        void noApprovedRecordsIsALiveNetWithNoLines() {                            // H2, N1, T-Net-1b
            ledger.loan(ama, ben, 500, USD);

            Home home = service.home(ama);

            assertThat(home.net()).isEqualTo(new Net.Live(List.of()));
            assertThat(home.loans()).contains(List.of());
        }

        @Test
        void aNewDisplayNameShowsOnTheNextLoad() {                                 // decided 2026-12-03
            jdbc.sql("UPDATE member SET display_name = 'Ama M.' WHERE member_id = :id").param("id", ama).update();

            assertThat(service.home(ama).displayName()).contains("Ama M.");
        }

        @Test
        void eachLoanOwedShowsWhatRepaymentRulesDecides() {                        // H3, L5, L6, L5 before L6
            UUID toFrank = ledger.approvedLoan(frank, ama, 1_000, USD);
            UUID toBen = ledger.approvedLoan(ben, ama, 2_000, USD);
            ledger.repayment(toBen);
            UUID toDan = ledger.approvedLoan(dan, ama, 3_000, USD);
            ledger.repayment(toDan);
            deactivate(frank);
            deactivate(dan);

            Map<UUID, LoanAction> actions = new HashMap<>();
            service.home(ama).loans().orElseThrow()
                    .forEach(l -> actions.put(l.loan().transactionId(), l.action()));

            assertThat(actions).isEqualTo(Map.of(
                    toFrank, LoanAction.LENDER_DEACTIVATED,
                    toBen, LoanAction.REPAYMENT_WAITING,
                    toDan, LoanAction.LENDER_DEACTIVATED));
        }

        @Test
        void loansMadeMinusLoansReceivedIsTheNetLine() {                           // H4, T-Net-3b
            ledger.approvedLoan(ama, ben, 1_000, USD);
            ledger.approvedLoan(chloe, ama, 400, USD);
            UUID waiting = ledger.approvedLoan(dan, ama, 300, USD);
            ledger.repayment(waiting);
            ledger.approve(ledger.repayment(ledger.approvedLoan(ama, eve, 700, USD)));
            ledger.approve(ledger.correction(ledger.approvedLoan(ama, ben, 900, USD)));
            ledger.loan(ama, ben, 50, USD);
            ledger.decline(ledger.loan(ama, ben, 60, USD));

            Home home = service.home(ama);

            assertThat(home.loans().orElseThrow()).hasSize(3);
            assertThat(home.net()).isEqualTo(new Net.Live(List.of(new NetLine(USD, madeMinusReceived(home)))));
        }

        @Test
        void lookingChangesNothing() {                                             // H5, Dashboard.Net-4, T-Net-4a
            example2();
            example3With(chloe);
            String before = everyTable();

            for (int i = 0; i < 10; i++) {
                service.home(ama);
                service.people(ama);
                service.person(ama, chloe);
                service.person(ama, frank);
            }

            assertThat(everyTable()).isEqualTo(before);
        }

        @Test
        void theNetAndTheLoansAreReadFromOneSnapshot() throws Exception {          // H6, 8.5, T-Net-3b
            // Ben keeps approving loans Ama sent him while Ama keeps loading Home. If the
            // net lines and the loans were read at two different moments, an approval
            // landing in between would make them disagree. Every load must agree.
            List<UUID> pending = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                pending.add(ledger.loan(ama, ben, 100 + i, USD));
            }
            ExecutorService threads = Executors.newFixedThreadPool(2);
            AtomicBoolean approving = new AtomicBoolean(true);
            try {
                Future<?> approver = threads.submit(() -> {
                    try {
                        for (UUID id : pending) {
                            ledger.approve(id);
                        }
                    } finally {
                        approving.set(false);
                    }
                });
                Future<Integer> viewer = threads.submit(() -> {
                    int loads = 0;
                    while (approving.get() || loads < 20) {
                        Home home = service.home(DashboardServiceIT.this.ama);
                        long net = home.net() instanceof Net.Live live && !live.lines().isEmpty()
                                ? live.lines().get(0).netMinor() : 0;
                        assertThat(net).as("load %d", loads).isEqualTo(madeMinusReceived(home));
                        loads++;
                    }
                    return loads;
                });
                approver.get();
                assertThat(viewer.get()).isGreaterThanOrEqualTo(20);
            } finally {
                threads.shutdownNow();
            }
        }

        @Test
        void aSuccessfulLoadIsRemembered() {                                       // H7
            example1();

            service.home(ama);

            assertThat(cache.lastKnown(ama)).contains(List.of(
                    new NetLine(EUR, -1_500), new NetLine(USD, 3_000), new NetLine(XAF, 10_000)));
        }
    }

    // ---- Degraded mode (7.6) ---------------------------------------------------------

    @Nested
    class DatabaseDown {

        @Test
        void homeShowsTheLastKnownNetAndNothingElse() {                            // D1
            example1();
            service.home(ama);

            Home home = offline.home(ama);

            assertThat(home.net()).isEqualTo(new Net.Cached(List.of(
                    new NetLine(EUR, -1_500), new NetLine(USD, 3_000), new NetLine(XAF, 10_000))));
            assertThat(home.displayName()).as("no name: it is read from the database").isEmpty();
            assertThat(home.queue()).isEmpty();
            assertThat(home.loans()).isEmpty();
        }

        @Test
        void afterARestartThereIsNothingToShow() {                                 // D2
            example1();

            Home home = offline.home(ama);

            assertThat(home.net()).isEqualTo(new Net.Unavailable());
            assertThat(home.displayName()).isEmpty();
            assertThat(home.queue()).isEmpty();
            assertThat(home.loans()).isEmpty();
        }

        @Test
        void anEmptyLastLoadIsShownAsAllSquareOffline() {                          // D1b, decided 2026-12-01
            service.home(ama);

            assertThat(offline.home(ama).net()).isEqualTo(new Net.Cached(List.of()));
        }

        @Test
        void oneMembersCacheIsNeverShownToAnother() {                              // D4, SEC-2
            example1();
            service.home(ama);

            assertThat(offline.home(ben).net()).isEqualTo(new Net.Unavailable());
        }

        @Test
        void peopleAndPersonLetTheFailureThrough() {                               // D3
            // The shared handler turns it into the offline page (503). Spring reports a
            // failure to open the snapshot as a TransactionException, and a failed query
            // as a DataAccessException: the handler must catch both.
            example2();

            assertThatThrownBy(() -> offline.people(ama))
                    .isInstanceOfAny(DataAccessException.class, TransactionException.class);
            assertThatThrownBy(() -> offline.person(ama, ben))
                    .isInstanceOfAny(DataAccessException.class, TransactionException.class);
        }
    }

    // ---- People (7.3) -----------------------------------------------------------------

    @Nested
    class People {

        @Test
        void example2FromAmasSide() {                                              // P-a, T-Cpty-1a
            example2();

            assertThat(service.people(ama))
                    .extracting(PersonLine::currency, PersonLine::otherName, PersonLine::balanceMinor,
                            PersonLine::otherActive)
                    .containsExactly(
                            tuple(EUR, "Dan", -1_500L, true),
                            tuple(USD, "Ben", 3_000L, true),
                            tuple(USD, "Eve", 0L, true),
                            tuple(XAF, "Chloé", 10_000L, true),
                            tuple(XAF, "Frank", 5_000L, false));
        }

        @Test
        void theSameBalanceFromBensSide() {                                        // P-b, 8.3
            example2();

            assertThat(service.people(ben))
                    .extracting(PersonLine::otherId, PersonLine::currency, PersonLine::balanceMinor)
                    .containsExactly(tuple(ama, USD, -3_000L));
        }
    }

    // ---- The person screen (7.4, Examples 3 to 5) -------------------------------------

    @Nested
    class Person {

        @Test
        void anUnknownIdTheViewerAndSomeoneWithOnlyPendingRecordsAreRefused() {    // A1-A3
            example2();

            for (UUID other : List.of(UUID.randomUUID(), ama, gina)) {
                assertThatThrownBy(() -> service.person(ama, other))
                        .as("other %s", other).isInstanceOf(NotPermittedException.class);
            }
        }

        @Test
        void aThirdMemberCannotOpenSomeoneElsesPair() {                            // A-sec, SEC-2
            ledger.approvedLoan(ama, ben, 1_000, USD);

            assertThatThrownBy(() -> service.person(chloe, ben)).isInstanceOf(NotPermittedException.class);
        }

        @Test
        void amasScreenForBenInExample3() {                                        // E3, T-Cpty-2a
            Example3 e = example3With(ben);

            PersonScreen screen = service.person(ama, ben);

            assertThat(screen.otherName()).isEqualTo("Ben");
            assertThat(screen.otherActive()).isTrue();
            assertThat(screen.cannotSettle()).isFalse();
            assertThat(screen.groups()).hasSize(1);
            CurrencyGroup usd = screen.groups().get(0);
            assertThat(usd.currency()).isEqualTo(USD);
            assertThat(usd.balanceMinor()).isEqualTo(3_000);
            assertThat(usd.records()).extracting(r -> r.transaction().id())
                    .containsExactly(e.lent12(), e.undo12(), e.lent50(), e.borrowed20());
            assertThat(usd.records())
                    .extracting(PersonRecord::direction, PersonRecord::targetDirection, PersonRecord::targetDate)
                    .containsExactly(
                            tuple(HistoryDirection.YOU_LENT, null, null),
                            tuple(HistoryDirection.CORRECTION, HistoryDirection.YOU_LENT, LocalDate.of(2026, 10, 1)),
                            tuple(HistoryDirection.YOU_LENT, null, null),
                            tuple(HistoryDirection.YOU_BORROWED, null, null));
        }

        @Test
        void example4Even() {                                                      // E4, A5
            example2();

            PersonScreen screen = service.person(ama, eve);

            assertThat(screen.groups()).singleElement().satisfies(group -> {
                assertThat(group.currency()).isEqualTo(USD);
                assertThat(group.balanceMinor()).isZero();
                assertThat(group.records()).hasSize(2);
            });
            assertThat(screen.cannotSettle()).isFalse();
            assertThat(screen.groups().get(0).records()).extracting(PersonRecord::direction)
                    .containsExactly(HistoryDirection.YOU_BORROWED, HistoryDirection.YOU_REPAID);
            assertThat(service.person(eve, ama).groups().get(0).records()).extracting(PersonRecord::direction)
                    .as("the same records from Eve's side")
                    .containsExactly(HistoryDirection.YOU_LENT, HistoryDirection.YOU_WERE_REPAID);
        }

        @Test
        void anUndoneRepaymentNamesTheRepaymentItUndoes() {                       // the correction's sentence
            UUID borrowed = on(2, 10, ledger.approvedLoan(eve, ama, 2_500, USD));
            UUID repaid = on(15, 10, ledger.approve(ledger.repayment(borrowed)));
            on(16, 10, ledger.approve(ledger.correction(repaid)));

            assertThat(service.person(ama, eve).groups().get(0).records())
                    .extracting(PersonRecord::direction, PersonRecord::targetDirection, PersonRecord::targetDate)
                    .containsExactly(
                            tuple(HistoryDirection.YOU_BORROWED, null, null),
                            tuple(HistoryDirection.YOU_REPAID, null, null),
                            tuple(HistoryDirection.CORRECTION, HistoryDirection.YOU_REPAID, LocalDate.of(2026, 10, 15)));
        }

        @Test
        void example5Deactivated() {                                               // E5, A4
            example2();

            PersonScreen screen = service.person(ama, frank);

            assertThat(screen.otherName()).isEqualTo("Frank");
            assertThat(screen.otherActive()).isFalse();
            assertThat(screen.cannotSettle()).isTrue();
            assertThat(screen.groups()).extracting(CurrencyGroup::currency, CurrencyGroup::balanceMinor)
                    .containsExactly(tuple(XAF, 5_000L));
        }

        @Test
        void aDeactivatedMemberAtZeroStillOpensWithNothingToSettle() {             // A6, decided 2026-12-01
            UUID lent = ledger.approvedLoan(ama, frank, 5_000, XAF);
            ledger.approve(ledger.repayment(lent));
            deactivate(frank);

            PersonScreen screen = service.person(ama, frank);

            assertThat(screen.otherActive()).isFalse();
            assertThat(screen.cannotSettle()).isFalse();
            assertThat(screen.groups()).extracting(CurrencyGroup::currency, CurrencyGroup::balanceMinor)
                    .containsExactly(tuple(XAF, 0L));
        }

        @Test
        void oneGroupPerCurrencyEachAddingUpToItsOwnBalance() {                    // G, decided 2026-12-01
            UUID usdLent = on(3, 10, ledger.approvedLoan(ama, ben, 5_000, USD));
            UUID xafBorrowed = on(1, 9, ledger.approvedLoan(ben, ama, 2_000, XAF));
            UUID usdBorrowed = on(10, 10, ledger.approvedLoan(ben, ama, 2_000, USD));
            UUID xafUndone = on(4, 9, ledger.approve(ledger.correction(xafBorrowed)));

            PersonScreen screen = service.person(ama, ben);

            assertThat(screen.groups()).extracting(CurrencyGroup::currency, CurrencyGroup::balanceMinor)
                    .containsExactly(tuple(USD, 3_000L), tuple(XAF, 0L));
            assertThat(screen.groups().get(0).records()).extracting(r -> r.transaction().id())
                    .containsExactly(usdLent, usdBorrowed);
            assertThat(screen.groups().get(1).records()).extracting(r -> r.transaction().id())
                    .containsExactly(xafBorrowed, xafUndone);
            for (CurrencyGroup group : screen.groups()) {
                long sum = group.records().stream().map(PersonRecord::transaction)
                        .mapToLong(t -> t.creditor().equals(ama) ? t.amountMinor() : -t.amountMinor()).sum();
                assertThat(sum).as(group.currency().getCurrencyCode()).isEqualTo(group.balanceMinor());
            }
        }

        @Test
        void theSamePairFromTheOtherSide() {                                       // 8.3 on the person screen
            example3With(ben);

            assertThat(service.person(ben, ama).groups())
                    .extracting(CurrencyGroup::currency, CurrencyGroup::balanceMinor)
                    .containsExactly(tuple(USD, -3_000L));
        }
    }

    // ---- the worked examples, as rows -------------------------------------------------

    record Example1(UUID lentBen50, UUID borrowedFromBen20, UUID lentChloe, UUID borrowedFromDan, UUID pending5) { }

    /** Section 6, Example 1. */
    private Example1 example1() {
        return new Example1(
                on(3, 10, ledger.approvedLoan(ama, ben, 5_000, USD)),
                on(10, 10, ledger.approvedLoan(ben, ama, 2_000, USD)),
                on(1, 9, ledger.approvedLoan(ama, chloe, 10_000, XAF)),
                on(20, 10, ledger.approvedLoan(dan, ama, 1_500, EUR)),
                ledger.loan(ama, ben, 500, USD));
    }

    /** Section 6, Example 2: Example 1, plus Eve (even), Frank (deactivated) and Gina (pending). */
    private void example2() {
        example1();
        UUID fromEve = on(2, 10, ledger.approvedLoan(eve, ama, 2_500, USD));
        on(15, 10, ledger.approve(ledger.repayment(fromEve)));
        on(5, 8, ledger.approvedLoan(ama, frank, 5_000, XAF));
        deactivate(frank);
        ledger.loan(gina, ama, 1_000, EUR);
    }

    record Example3(UUID lent12, UUID undo12, UUID lent50, UUID borrowed20) { }

    /** Section 6, Example 3, between Ama and {@code other}. */
    private Example3 example3With(UUID other) {
        UUID lent12 = on(1, 10, ledger.approvedLoan(ama, other, 1_200, USD));
        UUID lent50 = on(3, 10, ledger.approvedLoan(ama, other, 5_000, USD));
        UUID undo12 = on(4, 10, ledger.approve(ledger.correction(lent12)));
        UUID borrowed20 = on(10, 10, ledger.approvedLoan(other, ama, 2_000, USD));
        ledger.loan(ama, other, 500, USD);
        return new Example3(lent12, undo12, lent50, borrowed20);
    }

    // ---- helpers ------------------------------------------------------------------------

    private UUID on(int day, int month, UUID transactionId) {
        jdbc.sql("UPDATE transaction SET transaction_date = :d WHERE transaction_id = :id")
                .param("d", LocalDate.of(2026, month, day)).param("id", transactionId).update();
        return transactionId;
    }

    private void deactivate(UUID member) {
        jdbc.sql("UPDATE member SET status = 'deactivated' WHERE member_id = :id").param("id", member).update();
    }

    private static long madeMinusReceived(Home home) {
        return home.loans().orElseThrow().stream()
                .mapToLong(l -> l.loan().viewerIsLender() ? l.loan().amountMinor() : -l.loan().amountMinor())
                .sum();
    }

    /** Every row of every table the ledger writes, as one text, to compare before and after. */
    private static String everyTable() {
        StringBuilder all = new StringBuilder();
        for (String table : List.of("member", "transaction", "transaction_status_history", "notification")) {
            all.append(table).append(':').append(jdbc.sql(
                            "SELECT coalesce(string_agg(t::text, '|' ORDER BY t::text), '') FROM " + table + " t")
                    .query(String.class).single()).append('\n');
        }
        return all.toString();
    }
}