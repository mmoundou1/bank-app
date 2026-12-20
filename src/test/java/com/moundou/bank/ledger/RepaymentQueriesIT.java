package com.moundou.bank.ledger;

import com.moundou.bank.support.LedgerFixtures;
import com.moundou.bank.support.TestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.UUID;

import static com.moundou.bank.support.LedgerFixtures.USD;
import static com.moundou.bank.support.LedgerFixtures.XAF;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slow suite. The query behind the repayment form (MB-13): which loans a borrower is
 * offered to repay (Ledger.Repayment-8). Ama lent to Ben; Ben is the borrower.
 */
class RepaymentQueriesIT {

    private static JdbcClient jdbc;
    private LedgerFixtures ledger;
    private TransactionRepository repository;
    private UUID ama;
    private UUID ben;
    private UUID cleo;

    @BeforeAll
    static void migrate() {
        TestDatabase.migrateFromEmpty();
        jdbc = JdbcClient.create(TestDatabase.dataSource());
    }

    @BeforeEach
    void freshLedger() {
        jdbc.sql("TRUNCATE notification, transaction_status_history, transaction, allowed_email, member").update();
        ledger = new LedgerFixtures(jdbc);
        repository = ledger.repository();
        ama = ledger.member("Ama");
        ben = ledger.member("Ben");
        cleo = ledger.member("Cleo");
    }

    @Test
    void anApprovedLoanIsOfferedToItsBorrowerOnly() {                          // T-Repay-1a
        UUID lent = ledger.approvedLoan(ama, ben, 2000, USD);
        UUID other = ledger.approvedLoan(cleo, ben, 50_000, XAF);              // from another lender, another currency

        assertThat(repository.outstandingLoansOwedBy(ben))
                .extracting(LedgerTransaction::id).containsExactly(lent, other);
        assertThat(repository.outstandingLoansOwedBy(ama)).as("the lender owes nothing").isEmpty();
        assertThat(repository.outstandingLoansOwedBy(cleo)).isEmpty();
    }

    @Test
    void pendingDeclinedAndCancelledLoansAreNotOffered() {                     // T-Repay-8a
        ledger.loan(ama, ben, 100, USD);
        ledger.decline(ledger.loan(ama, ben, 200, USD));
        ledger.cancel(ledger.loan(ama, ben, 300, USD));

        assertThat(repository.outstandingLoansOwedBy(ben)).isEmpty();
    }

    @Test
    void aSettledLoanIsNotOffered() {                                          // T-Repay-8a
        UUID lent = ledger.approvedLoan(ama, ben, 2000, USD);
        ledger.approve(ledger.repayment(lent));

        assertThat(repository.outstandingLoansOwedBy(ben)).isEmpty();
    }

    @Test
    void aReversedLoanIsNotOffered() {                                         // T-Repay-8d
        UUID lent = ledger.approvedLoan(ama, ben, 2000, USD);
        ledger.approve(ledger.correction(lent));

        assertThat(repository.outstandingLoansOwedBy(ben)).isEmpty();
    }

    @Test
    void aLoanStaysOfferedWhileSomethingIsLeftFreeToPay() {                    // T-Repay-8e (SRS 1.20)
        UUID lent = ledger.approvedLoan(ama, ben, 10_000, USD);
        ledger.repayment(lent, 3_000, USD);                                    // $30 waiting, $70 free
        assertThat(repository.outstandingLoansOwedBy(ben)).extracting(LedgerTransaction::id).containsExactly(lent);

        UUID rest = ledger.repayment(lent, 7_000, USD);                        // everything left is waiting
        assertThat(repository.outstandingLoansOwedBy(ben)).isEmpty();

        ledger.decline(rest);                                                  // $70 free again
        assertThat(repository.outstandingLoansOwedBy(ben)).extracting(LedgerTransaction::id).containsExactly(lent);
    }

    @Test
    void aLoanPaidInPartIsStillOfferedAndOutstanding() {                       // T-Repay-4a, -5a (SRS 1.20)
        UUID lent = ledger.approvedLoan(ama, ben, 10_000, USD);
        ledger.approve(ledger.repayment(lent, 3_000, USD));

        assertThat(repository.outstandingLoansOwedBy(ben)).extracting(LedgerTransaction::id).containsExactly(lent);
        assertThat(repository.loanLifecycle(lent)).isEqualTo(LoanLifecycle.OUTSTANDING);

        ledger.approve(ledger.repayment(lent, 7_000, USD));

        assertThat(repository.outstandingLoansOwedBy(ben)).isEmpty();
        assertThat(repository.loanLifecycle(lent)).isEqualTo(LoanLifecycle.SETTLED);
    }

    @Test
    void aLoanWhoseRepaymentWasReversedIsOfferedAgain() {                      // T-Repay-10a
        UUID lent = ledger.approvedLoan(ama, ben, 2000, USD);
        UUID repaid = ledger.approve(ledger.repayment(lent));
        ledger.approve(ledger.correction(repaid));

        assertThat(repository.outstandingLoansOwedBy(ben)).extracting(LedgerTransaction::id).containsExactly(lent);
        assertThat(repository.loanLifecycle(lent)).isEqualTo(LoanLifecycle.OUTSTANDING);
    }

    @Test
    void aPendingCorrectionOfTheLoanHidesItButADeclinedOneDoesNot() {          // T-Repay-10c (SRS 1.20)
        UUID lent = ledger.approvedLoan(ama, ben, 2000, USD);
        UUID pending = ledger.correction(lent);
        assertThat(repository.outstandingLoansOwedBy(ben)).isEmpty();

        ledger.decline(pending);
        assertThat(repository.outstandingLoansOwedBy(ben)).extracting(LedgerTransaction::id).containsExactly(lent);
    }

    @Test
    void everyLoanOfferedIsOutstandingByTheLifecycleToo() {
        UUID a = ledger.approvedLoan(ama, ben, 100, USD);
        UUID b = ledger.approvedLoan(ama, ben, 200, USD);
        ledger.approve(ledger.repayment(b));
        UUID c = ledger.approvedLoan(cleo, ben, 300, USD);
        ledger.approve(ledger.correction(c));

        assertThat(repository.outstandingLoansOwedBy(ben)).allSatisfy(loan ->
                assertThat(repository.loanLifecycle(loan.id())).isEqualTo(LoanLifecycle.OUTSTANDING));
        assertThat(repository.outstandingLoansOwedBy(ben)).extracting(LedgerTransaction::id).containsExactly(a);
    }

    // ---- loanPosition: the three facts behind LoanPosition (SRS 1.20, CR-25) ----------------

    @Test
    void theDrawingFromTheRows() {                                             // Loan settlement 7.1
        UUID lent = ledger.approvedLoan(ama, ben, 100_000, USD);
        ledger.approve(ledger.repayment(lent, 20_000, USD));                   // paid
        ledger.repayment(lent, 30_000, USD);                                   // waiting
        ledger.decline(ledger.repayment(lent, 10_000, USD));                   // neither
        ledger.cancel(ledger.repayment(lent, 10_000, USD));                    // neither
        UUID reversed = ledger.approve(ledger.repayment(lent, 5_000, USD));
        ledger.approve(ledger.correction(reversed));                           // paid, then undone: neither

        assertThat(repository.loanPosition(lent)).contains(new LoanPosition(100_000, 20_000, 30_000));
    }

    @Test
    void undoingOneOfSeveralRepaymentsBringsBackOnlyItsOwnAmount() {           // T-Hist-9d (query side)
        UUID lent = ledger.approvedLoan(ama, ben, 100_000, USD);
        UUID january = ledger.approve(ledger.repayment(lent, 20_000, USD));
        ledger.approve(ledger.repayment(lent, 30_000, USD));
        ledger.approve(ledger.repayment(lent, 50_000, USD));
        assertThat(repository.loanLifecycle(lent)).isEqualTo(LoanLifecycle.SETTLED);

        ledger.approve(ledger.correction(january));

        assertThat(repository.loanLifecycle(lent)).isEqualTo(LoanLifecycle.OUTSTANDING);
        assertThat(repository.loanPosition(lent)).contains(new LoanPosition(100_000, 80_000, 0));
    }

    @Test
    void onlyAnApprovedLoanThatIsNotReversedHasAPosition() {
        UUID pending = ledger.loan(ama, ben, 2000, USD);
        UUID reversed = ledger.approvedLoan(ama, ben, 2000, USD);
        ledger.approve(ledger.correction(reversed));
        UUID lent = ledger.approvedLoan(ama, ben, 2000, USD);
        UUID repayment = ledger.repayment(lent, 500, USD);

        assertThat(repository.loanPosition(pending)).isEmpty();
        assertThat(repository.loanPosition(reversed)).isEmpty();
        assertThat(repository.loanPosition(repayment)).as("a repayment is not a loan").isEmpty();
        assertThat(repository.loanPosition(UUID.randomUUID())).isEmpty();
        assertThat(repository.loanPosition(lent)).contains(new LoanPosition(2000, 0, 500));
    }

    @Test
    void repaymentsOfOtherLoansDoNotCount() {
        UUID first = ledger.approvedLoan(ama, ben, 2000, USD);
        UUID second = ledger.approvedLoan(ama, ben, 3000, USD);
        ledger.approve(ledger.repayment(second, 1000, USD));
        ledger.repayment(second, 500, USD);

        assertThat(repository.loanPosition(first)).contains(new LoanPosition(2000, 0, 0));
    }
}
