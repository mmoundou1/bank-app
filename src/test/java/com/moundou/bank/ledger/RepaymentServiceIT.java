package com.moundou.bank.ledger;

import com.moundou.bank.NotPermittedException;
import com.moundou.bank.ledger.RepaymentService.Outcome;
import com.moundou.bank.ledger.RepaymentService.RepaymentRequest;
import com.moundou.bank.support.LedgerFixtures;
import com.moundou.bank.support.MutableClock;
import com.moundou.bank.support.TestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.moundou.bank.support.LedgerFixtures.USD;
import static com.moundou.bank.support.LedgerFixtures.XAF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Slow suite. Recording a repayment (MB-13) through the real Spring context, against
 * Postgres with the migrations applied. Ama lent Ben $100.00; Ben records paying it back.
 * Approving the repayment is DualConfirmationService's job and is tested there; here the
 * repayment only has to be saved Pending, or refused with nothing saved.
 */
@SpringBootTest
class RepaymentServiceIT {

    /** 2026-10-18 23:30 UTC: already the 19th in Douala, where the fixture members live. */
    static final Instant NOW = Instant.parse("2026-10-18T23:30:00Z");

    @TestConfiguration
    static class Time {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(NOW);
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.migrateFromEmpty();
        registry.add("spring.datasource.url", TestDatabase::jdbcUrl);
        registry.add("spring.datasource.username", TestDatabase::username);
        registry.add("spring.datasource.password", TestDatabase::password);
    }

    @Autowired RepaymentService repayments;
    @Autowired MutableClock clock;

    JdbcClient jdbc;
    LedgerFixtures ledger;
    UUID ama;
    UUID ben;
    UUID cleo;
    UUID loan;

    @BeforeEach
    void amaLentBenOneHundredDollars() {
        clock.set(NOW);
        jdbc = JdbcClient.create(TestDatabase.dataSource());
        jdbc.sql("TRUNCATE notification, transaction_status_history, transaction, allowed_email, member").update();
        ledger = new LedgerFixtures(jdbc);
        ama = ledger.member("Ama");
        ben = ledger.member("Ben");
        cleo = ledger.member("Cleo");
        loan = ledger.approvedLoan(ama, ben, 10_000, USD);
    }

    // ---- helpers ------------------------------------------------------------------

    RepaymentRequest repay(UUID loanId, String amount, String currency) {
        return new RepaymentRequest(loanId, amount, currency, UUID.randomUUID());
    }

    Outcome submit(UUID actor, RepaymentRequest request) {
        return repayments.submit(actor, request, Locale.ENGLISH);
    }

    LedgerTransaction recorded(Outcome outcome) {
        assertThat(outcome).isInstanceOf(Outcome.Recorded.class);
        return ((Outcome.Recorded) outcome).transaction();
    }

    /** The free-to-pay amount the service reported, when the amount was more than that. */
    Outcome.TooMuch tooMuch(Outcome outcome) {
        assertThat(outcome).isInstanceOf(Outcome.TooMuch.class);
        return (Outcome.TooMuch) outcome;
    }

    Map<String, String> rejected(Outcome outcome) {
        assertThat(outcome).isInstanceOf(Outcome.Rejected.class);
        return ((Outcome.Rejected) outcome).fieldErrors();
    }

    static final String LENDER_DEACTIVATED = "ledger.repayment.loan.lenderDeactivated";   // Ledger.Repayment-11

    void deactivate(UUID member) {
        jdbc.sql("UPDATE member SET status = 'deactivated' WHERE member_id = :m").param("m", member).update();
    }

    /** Alerts queued for any transaction. */
    int alerts() {
        return jdbc.sql("SELECT count(*) FROM notification").query(Integer.class).single();
    }

    /** Repayments of the loan, whatever their state. */
    int repaymentsOfTheLoan() {
        return jdbc.sql("SELECT count(*) FROM transaction WHERE settles_transaction_id = :l")
                .param("l", loan).query(Integer.class).single();
    }

    Map<String, Long> netPositions() {
        return jdbc.sql("SELECT member_id::text || ' ' || currency, net_minor FROM member_net")
                .query((rs, i) -> Map.entry(rs.getString(1), rs.getLong(2))).list()
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    // ---- a valid repayment --------------------------------------------------------

    @Nested
    class Recorded {

        @Test
        void isSavedPendingFromBorrowerToLenderAgainstTheLoan() {   // T-Repay-2a, -7b, D2
            LedgerTransaction r = recorded(submit(ben, repay(loan, "100.00", "USD")));

            assertThat(r.kind()).isEqualTo(TransactionKind.REPAYMENT);
            assertThat(r.status()).isEqualTo(TransactionStatus.PENDING);
            assertThat(r.creditor()).as("the borrower gains a claim back").isEqualTo(ben);
            assertThat(r.debtor()).isEqualTo(ama);
            assertThat(r.amountMinor()).isEqualTo(10_000);
            assertThat(r.currency()).isEqualTo(USD);
            assertThat(r.settlesTransactionId()).isEqualTo(loan);
            assertThat(r.initiatedBy()).isEqualTo(ben);
        }

        @Test
        void isDatedTodayWhereTheBorrowerLives() {   // Ledger.Entry-12, CON-8
            LedgerTransaction r = recorded(submit(ben, repay(loan, "100.00", "USD")));
            assertThat(r.transactionDate()).isEqualTo(LocalDate.of(2026, 10, 19));
        }

        @Test
        void changesNoBalanceAndAlertsTheLenderOnly() {   // T-Repay-2a, T-NPend-1a
            Map<String, Long> before = netPositions();
            LedgerTransaction r = recorded(submit(ben, repay(loan, "100.00", "USD")));

            assertThat(netPositions()).isEqualTo(before);
            assertThat(jdbc.sql("SELECT recipient_id, kind FROM notification WHERE transaction_id = :t")
                    .param("t", r.id())
                    .query((rs, n) -> List.<Object>of(rs.getObject(1, UUID.class), rs.getString(2))).list())
                    .containsExactly(List.of(ama, "pending_alert"));
            assertThat(jdbc.sql("SELECT count(*) FROM transaction_status_history WHERE transaction_id = :t")
                    .param("t", r.id()).query(Integer.class).single()).isOne();
        }

        @Test
        void hidesTheLoanFromTheListUntilItIsDecided() {   // T-Repay-8e
            recorded(submit(ben, repay(loan, "100.00", "USD")));
            assertThat(repayments.outstandingLoansOwedBy(ben)).isEmpty();
            assertThat(repayments.viewTransaction(ben, loan)).isEmpty();
        }

        @Test
        void lessThanTheLoanIsRecorded() {   // T-Repay-5a (SRS 1.20: previously refused)
            LedgerTransaction r = recorded(submit(ben, repay(loan, "60.00", "USD")));

            assertThat(r.amountMinor()).isEqualTo(6_000);
            assertThat(r.status()).isEqualTo(TransactionStatus.PENDING);
            assertThat(repayments.outstandingLoansOwedBy(ben)).as("$40 still free to pay")
                    .extracting(rl -> rl.loan().id()).containsExactly(loan);
        }

        @Test
        void aSecondRepaymentWhileTheFirstIsWaiting() {   // T-Repay-8e (SRS 1.20), decision 1 option B
            recorded(submit(ben, repay(loan, "30.00", "USD")));
            recorded(submit(ben, repay(loan, "70.00", "USD")));

            assertThat(repaymentsOfTheLoan()).isEqualTo(2);
            assertThat(repayments.outstandingLoansOwedBy(ben)).as("nothing left free to pay").isEmpty();
        }

        @Test
        void exactlyWhatIsFreeToPayIsRecordedWhileOthersWait() {   // T-Repay-7c, second half
            UUID big = ledger.approvedLoan(ama, ben, 100_000, USD);
            ledger.repayment(big, 20_000, USD);
            ledger.repayment(big, 30_000, USD);

            assertThat(recorded(submit(ben, repay(big, "500.00", "USD"))).amountMinor()).isEqualTo(50_000);
        }

        @Test
        void aLoanPaidInPartCanBePaidAgain() {   // T-Repay-4a, the borrower's side
            ledger.approve(ledger.repayment(loan, 3_000, USD));

            assertThat(recorded(submit(ben, repay(loan, "70.00", "USD"))).amountMinor()).isEqualTo(7_000);
        }

        @Test
        void aLoanWhoseRepaymentWasDeclinedCanBeRepaidAgain() {   // T-Repay-8e
            ledger.decline(ledger.repayment(loan));
            recorded(submit(ben, repay(loan, "100.00", "USD")));
        }

        @Test
        void aLoanWhoseRepaymentWasReversedCanBeRepaidAgain() {   // T-Repay-10a
            UUID first = ledger.approve(ledger.repayment(loan));
            ledger.approve(ledger.correction(first));
            recorded(submit(ben, repay(loan, "100.00", "USD")));
        }

        @Test
        void anXafLoanIsRepaidInWholeFrancs() {   // T-Entry-13a applied to repayments
            UUID francs = ledger.approvedLoan(ama, ben, 10_000, XAF);
            LedgerTransaction r = recorded(submit(ben, repay(francs, "10000", "XAF")));
            assertThat(r.amountMinor()).isEqualTo(10_000);
        }
    }

    // ---- refused: nothing is saved ------------------------------------------------

    @Nested
    class Refused {

        @Test
        void moreThanTheLoan() {   // T-Repay-7a
            assertThat(tooMuch(submit(ben, repay(loan, "120.00", "USD"))))
                    .isEqualTo(new Outcome.TooMuch(10_000, USD));
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void moreThanIsFreeToPayWhileOthersWait() {   // T-Repay-7c, first half
            UUID big = ledger.approvedLoan(ama, ben, 100_000, USD);
            ledger.repayment(big, 20_000, USD);
            ledger.repayment(big, 30_000, USD);

            assertThat(tooMuch(submit(ben, repay(big, "500.01", "USD"))))
                    .as("the amount in the message is what is free to pay, not what is owed")
                    .isEqualTo(new Outcome.TooMuch(50_000, USD));
            assertThat(alerts()).isZero();
        }

        @Test
        void moreThanIsLeftOnALoanPaidInPart() {   // T-Repay-7a after a partial repayment
            ledger.approve(ledger.repayment(loan, 3_000, USD));

            assertThat(tooMuch(submit(ben, repay(loan, "70.01", "USD"))))
                    .isEqualTo(new Outcome.TooMuch(7_000, USD));
        }

        @Test
        void zeroIsNotARepayment() {   // Ledger.Repayment-5: a positive amount
            assertThat(rejected(submit(ben, repay(loan, "0.00", "USD"))))
                    .containsExactly(Map.entry("amount", Amounts.NOT_POSITIVE));
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void anAmountThatIsNotANumber() {
            assertThat(rejected(submit(ben, repay(loan, "a hundred", "USD"))))
                    .containsEntry("amount", Amounts.NOT_A_NUMBER);
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void anotherCurrency() {   // T-Repay-9a, through the service
            UUID francs = ledger.approvedLoan(ama, ben, 10_000, XAF);
            assertThat(rejected(submit(ben, repay(francs, "100.00", "USD"))))
                    .containsEntry("currency", "ledger.repayment.currency.mismatch");
        }

        @Test
        void anUnknownOrMissingCurrency() {
            assertThat(rejected(submit(ben, repay(loan, "100.00", "XYZ")))).containsKey("currency");
            assertThat(rejected(submit(ben, repay(loan, "100.00", null)))).containsKey("currency");
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void aSettledLoan() {   // T-Repay-10b
            ledger.approve(ledger.repayment(loan));
            int before = repaymentsOfTheLoan();
            assertThat(rejected(submit(ben, repay(loan, "100.00", "USD"))))
                    .containsExactly(Map.entry("loan", "ledger.repayment.loan.notOutstanding"));
            assertThat(repaymentsOfTheLoan()).isEqualTo(before);
        }

        @Test
        void aReversedLoan() {   // T-Repay-10b
            ledger.approve(ledger.correction(loan));
            assertThat(rejected(submit(ben, repay(loan, "100.00", "USD"))))
                    .containsExactly(Map.entry("loan", "ledger.repayment.loan.notOutstanding"));
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void aLoanWhoseUndoIsWaiting() {   // T-Repay-10c, Ledger.Repayment-10 (SRS 1.20)
            ledger.correction(loan);                                           // pending

            assertThat(rejected(submit(ben, repay(loan, "10.00", "USD"))))
                    .containsExactly(Map.entry("loan", "ledger.repayment.loan.notOutstanding"));
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void aLoanThatAlreadyHasARepaymentPending() {   // T-Repay-8e, a second tab
            // Everything left is waiting, so nothing is free to pay: the loan is not on offer.
            recorded(submit(ben, repay(loan, "100.00", "USD")));
            assertThat(rejected(submit(ben, repay(loan, "100.00", "USD"))))
                    .containsEntry("loan", "ledger.repayment.loan.notOutstanding");
            assertThat(repaymentsOfTheLoan()).isOne();
        }

        @Test
        void aLoanThatWasNeverApproved() {   // T-Repay-8a
            UUID pending = ledger.loan(ama, ben, 10_000, USD);
            assertThat(rejected(submit(ben, repay(pending, "100.00", "USD")))).containsKey("loan");
        }

        @Test
        void somethingThatIsNotALoan() {   // a hand-made POST naming a repayment
            UUID repayment = ledger.approve(ledger.repayment(ledger.approvedLoan(ben, ama, 500, USD)));
            assertThat(rejected(submit(ama, repay(repayment, "5.00", "USD")))).containsKey("loan");
        }

        @Test
        void theLenderRepayingTheirOwnLoan() {   // only the borrower repays
            assertThat(rejected(submit(ama, repay(loan, "100.00", "USD")))).containsKey("loan");
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void someoneOutsideTheLoan() {   // T-Hist-7a in spirit: no access to others' loans
            assertThat(rejected(submit(cleo, repay(loan, "100.00", "USD")))).containsKey("loan");
            assertThat(repayments.viewTransaction(cleo, loan)).isEmpty();
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void aLoanThatDoesNotExistGetsTheSameAnswerAsSomeoneElsesLoan() {   // T-Hist-7a in spirit
            // An outsider can't tell "doesn't exist" from "not yours": both are "no longer
            // outstanding", as /repayments/new?loan= already answers both.
            Map<String, String> someoneElses = rejected(submit(cleo, repay(loan, "100.00", "USD")));
            Map<String, String> doesNotExist = rejected(submit(cleo, repay(UUID.randomUUID(), "100.00", "USD")));

            assertThat(doesNotExist)
                    .isEqualTo(someoneElses)
                    .containsExactly(Map.entry("loan", "ledger.repayment.loan.notOutstanding"));
        }

        @Test
        void aRequestNamingNoLoan() {   // a hand-made POST without loanId
            assertThat(rejected(submit(ben, repay(null, "100.00", "USD"))))
                    .containsExactly(Map.entry("loan", "ledger.repayment.loan.notOutstanding"));
            assertThat(alerts()).isZero();
        }

        @Test
        void aDeactivatedBorrower() {   // Auth.Login-5
            jdbc.sql("UPDATE member SET status = 'deactivated' WHERE member_id = :m").param("m", ben).update();
            assertThatThrownBy(() -> submit(ben, repay(loan, "100.00", "USD")))
                    .isInstanceOf(NotPermittedException.class);
            assertThatThrownBy(() -> repayments.outstandingLoansOwedBy(ben))
                    .isInstanceOf(NotPermittedException.class);
            assertThat(repaymentsOfTheLoan()).isZero();
        }

        @Test
        void aLoanWhoseLenderIsDeactivated() {   // T-Repay-11a, Ledger.Repayment-11 (CR-21)
            deactivate(ama);
            assertThat(rejected(submit(ben, repay(loan, "100.00", "USD"))))
                    .containsExactly(Map.entry("loan", LENDER_DEACTIVATED));
            assertThat(repaymentsOfTheLoan()).as("no record").isZero();
            assertThat(alerts()).as("no alert queued").isZero();
        }

        @Test
        void aDeactivatedLenderIsGivenAsTheReasonEvenWithARepaymentAlreadyPending() {   // rule L5 before L6
            // Ben recorded a repayment; Ama was deactivated before approving it. A second
            // submit is refused because of the lasting fact (Ama can never approve), not
            // because a repayment is pending: that one will wait for ever too, and Ben can
            // only cancel it (Ledger.Approval-11).
            recorded(submit(ben, repay(loan, "100.00", "USD")));
            deactivate(ama);
            assertThat(rejected(submit(ben, repay(loan, "100.00", "USD"))))
                    .containsExactly(Map.entry("loan", LENDER_DEACTIVATED));
            assertThat(repaymentsOfTheLoan()).isOne();
        }
    }

    // ---- a request without a submission key ---------------------------------------

    /**
     * Every form carries a submission key (Technical Design D1, Ledger.Entry-14), so only a
     * hand-made request arrives without one. Like CompensationService, the service refuses
     * it at the top: no answer about the loan, the currency or the amount, nothing locked,
     * nothing saved.
     */
    @Nested
    class WithoutASubmissionKey {

        RepaymentRequest withoutKey(UUID loanId, String amount, String currency) {
            return new RepaymentRequest(loanId, amount, currency, null);
        }

        @Test
        void isRefusedAndNothingIsSaved() {
            assertThatThrownBy(() -> submit(ben, withoutKey(loan, "100.00", "USD")))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("submissionKey");
            assertThat(repaymentsOfTheLoan()).isZero();
            assertThat(alerts()).isZero();
        }

        @Test
        void isRefusedBeforeTheLoanIsLookedUp() {
            assertThatThrownBy(() -> submit(ben, withoutKey(UUID.randomUUID(), "100.00", "USD")))
                    .as("a loan that doesn't exist")
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("submissionKey");
            assertThatThrownBy(() -> submit(cleo, withoutKey(loan, "100.00", "USD")))
                    .as("someone else's loan")
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("submissionKey");
        }

        @Test
        void isRefusedBeforeTheCurrencyIsRead() {
            assertThatThrownBy(() -> submit(ben, withoutKey(loan, "100.00", "XYZ")))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("submissionKey");
        }
    }

    // ---- the two read methods -----------------------------------------------------

    @Test
    void theBorrowerSeesTheLoanAndTheLenderDoesNot() {   // T-Repay-1a
        assertThat(repayments.outstandingLoansOwedBy(ben)).extracting(rl -> rl.loan().id()).containsExactly(loan);
        assertThat(repayments.viewTransaction(ben, loan)).map(rl -> rl.loan().id()).contains(loan);
        assertThat(repayments.outstandingLoansOwedBy(ama)).isEmpty();
        assertThat(repayments.viewTransaction(ama, loan)).isEmpty();
        assertThat(repayments.viewTransaction(ben, UUID.randomUUID())).isEmpty();
    }

    @Test
    void aLoanWhoseLenderIsDeactivatedIsNotOffered() {   // T-Repay-8f, Ledger.Repayment-8 (CR-21)
        UUID fromCleo = ledger.approvedLoan(cleo, ben, 50_000, XAF);
        deactivate(ama);

        assertThat(repayments.outstandingLoansOwedBy(ben))
                .as("only the loan from the active lender").extracting(rl -> rl.loan().id()).containsExactly(fromCleo);
        assertThat(repayments.viewTransaction(ben, loan))
                .as("/repayments/new?loan= for Ama's loan offers nothing to fill in").isEmpty();
    }

    @Test
    void eachLoanOnOfferCarriesWhereItStands() {   // SRS 1.20, CR-25: the list and the form show owed and waiting
        ledger.approve(ledger.repayment(loan, 3_000, USD));
        ledger.repayment(loan, 2_000, USD);

        assertThat(repayments.outstandingLoansOwedBy(ben)).singleElement()
                .satisfies(rl -> {
                    assertThat(rl.loan().id()).isEqualTo(loan);
                    assertThat(rl.position()).isEqualTo(new LoanPosition(10_000, 3_000, 2_000));
                });
        assertThat(repayments.viewTransaction(ben, loan)).map(RepayableLoan::position)
                .contains(new LoanPosition(10_000, 3_000, 2_000));
    }

    @Test
    void aLoanIsOfferedAgainWhenItsLenderIsReactivated() {   // CR-21: the fact is read each time, never stored
        deactivate(ama);
        assertThat(repayments.outstandingLoansOwedBy(ben)).isEmpty();
        jdbc.sql("UPDATE member SET status = 'active' WHERE member_id = :m").param("m", ama).update();
        assertThat(repayments.outstandingLoansOwedBy(ben)).extracting(rl -> rl.loan().id()).containsExactly(loan);
    }

    // ---- retries and races ------------------------------------------------------------

    @Test
    void aRetryOfTheSameSubmissionIsRecordedOnce() {   // Ledger.Entry-14
        RepaymentRequest once = repay(loan, "100.00", "USD");
        LedgerTransaction first = recorded(submit(ben, once));

        Outcome again = submit(ben, once);
        assertThat(again).isEqualTo(new Outcome.Recorded(first, true));
        assertThat(repaymentsOfTheLoan()).isOne();
    }

    @Test
    void retriesArrivingTogetherAreRecordedOnceAndAllSayRecorded() throws Exception {   // T-Entry-14a
        for (int run = 0; run < 20; run++) {
            amaLentBenOneHundredDollars();
            RepaymentRequest once = repay(loan, "100.00", "USD");
            List<Outcome> outcomes = together(4, () -> submit(ben, once));

            assertThat(outcomes).as("run %d: a double-tap must not tell Ben the loan is gone", run)
                    .allMatch(o -> o instanceof Outcome.Recorded);
            assertThat(outcomes.stream().map(o -> ((Outcome.Recorded) o).transaction().id()).distinct()).hasSize(1);
            assertThat(repaymentsOfTheLoan()).isOne();
        }
    }

    @Test
    void twoTabsSubmittingAtOnceRecordOneRepayment() throws Exception {   // the loan lock
        for (int run = 0; run < 20; run++) {
            amaLentBenOneHundredDollars();
            List<Outcome> outcomes = together(2, () -> submit(ben, repay(loan, "100.00", "USD")));

            assertThat(outcomes).as("run %d", run).filteredOn(o -> o instanceof Outcome.Recorded).hasSize(1);
            assertThat(outcomes).filteredOn(o -> o instanceof Outcome.Rejected).singleElement()
                    .isEqualTo(new Outcome.Rejected(Map.of("loan", "ledger.repayment.loan.notOutstanding")));
            assertThat(repaymentsOfTheLoan()).isOne();
        }
    }

    @Test
    void twoPartialRepaymentsRacingForTheSameFreeAmount() throws Exception {   // T-Repay-8b (SRS 1.20)
        for (int run = 0; run < 50; run++) {
            amaLentBenOneHundredDollars();
            List<Outcome> outcomes = together(2, () -> submit(ben, repay(loan, "60.00", "USD")));

            assertThat(outcomes).as("run %d", run).filteredOn(o -> o instanceof Outcome.Recorded).hasSize(1);
            assertThat(outcomes).as("run %d: the second reads the bar after the first", run)
                    .filteredOn(o -> o instanceof Outcome.TooMuch).singleElement()
                    .isEqualTo(new Outcome.TooMuch(4_000, USD));
            assertThat(repaymentsOfTheLoan()).isOne();
        }
    }

    /** Runs {@code attempt} on {@code n} threads at once and collects every answer. */
    static List<Outcome> together(int n, Callable<Outcome> attempt) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            List<Future<Outcome>> futures = pool.invokeAll(IntStream.range(0, n).mapToObj(i -> attempt).toList());
            List<Outcome> outcomes = new java.util.ArrayList<>();
            for (Future<Outcome> f : futures) {
                outcomes.add(f.get());
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }
}
