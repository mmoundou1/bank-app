package com.moundou.bank.ledger;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fast suite. Where one loan stands: the bar drawn for MB-52, in code. This is the
 * specification for LoanPosition: when every test passes, the arithmetic is right.
 *
 *   | paid (approved) | waiting (pending) | free to pay |
 *   |<----------------- amount --------------------------->|
 *                     |<------------ owed --------------->|
 *
 *   owed        = amount - paid                  (Appendix A, Outstanding)
 *   free to pay = owed - waiting                 (Ledger.Repayment-5)
 *   settled     = nothing owed                   (Appendix A, Settled; Ledger.Repayment-4)
 *
 * Amounts are minor units (cents; INT-1). LoanPosition only holds three facts the
 * repository reads under the loan's lock, so nothing here touches a database.
 * SRS 1.20, CR-25 (MB-59).
 */
class LoanPositionTests {

    // The drawing: a $1,000 loan, $200 paid, $300 waiting.
    static final LoanPosition DRAWING = new LoanPosition(100_000, 20_000, 30_000);

    @Nested
    class TheFigures {

        @Test
        void owedIsTheAmountLessWhatIsPaid() {
            assertThat(DRAWING.owedMinor()).isEqualTo(80_000);
        }

        @Test
        void freeToPayIsWhatIsOwedLessWhatIsWaiting() {
            assertThat(DRAWING.freeToPayMinor()).isEqualTo(50_000);
        }

        @Test
        void aNewLoanIsOwedAndFreeToPayInFull() {
            LoanPosition fresh = new LoanPosition(100_000, 0, 0);

            assertThat(fresh.owedMinor()).isEqualTo(100_000);
            assertThat(fresh.freeToPayMinor()).isEqualTo(100_000);
            assertThat(fresh.settled()).isFalse();
        }

        @Test
        void approvingTheWaitingAmountMovesItToPaidWithoutCountingItTwice() {   // scenario 2
            LoanPosition afterApproval = new LoanPosition(100_000, 50_000, 0);

            assertThat(afterApproval.owedMinor()).isEqualTo(50_000);
            assertThat(afterApproval.freeToPayMinor()).isEqualTo(DRAWING.freeToPayMinor());
        }

        @Test
        void decliningTheWaitingAmountFreesItAgain() {                          // scenario 3
            LoanPosition afterDecline = new LoanPosition(100_000, 20_000, 0);

            assertThat(afterDecline.freeToPayMinor()).isEqualTo(80_000);
        }
    }

    @Nested
    class Settled {

        @Test
        void aLoanIsSettledOncePaidReachesItsAmount() {                         // T-Repay-4a
            LoanPosition paidOff = new LoanPosition(10_000, 10_000, 0);

            assertThat(paidOff.owedMinor()).isZero();
            assertThat(paidOff.freeToPayMinor()).isZero();
            assertThat(paidOff.settled()).isTrue();
        }

        @Test
        void aLoanWithEverythingLeftWaitingIsNotSettled() {                     // Home's L6
            LoanPosition allWaiting = new LoanPosition(10_000, 3_000, 7_000);

            assertThat(allWaiting.freeToPayMinor()).isZero();
            assertThat(allWaiting.settled()).isFalse();
        }
    }

    @Nested
    class WhatANewRepaymentMayBe {                                              // Ledger.Repayment-5, -7

        @Test
        void exactlyWhatIsFreeToPayIsAllowed() {                                // T-Repay-7c
            assertThat(DRAWING.allows(50_000)).isTrue();
        }

        @Test
        void oneCentMoreIsNot() {                                               // T-Repay-7c
            assertThat(DRAWING.allows(50_001)).isFalse();
        }

        @Test
        void lessThanWhatIsFreeToPayIsAllowed() {                               // T-Repay-5a
            assertThat(new LoanPosition(10_000, 0, 0).allows(6_000)).isTrue();
        }

        @Test
        void zeroAndNegativeAmountsAreNot() {
            assertThat(DRAWING.allows(0)).isFalse();
            assertThat(DRAWING.allows(-1)).isFalse();
        }

        @Test
        void nothingIsAllowedOnASettledLoan() {
            assertThat(new LoanPosition(10_000, 10_000, 0).allows(1)).isFalse();
        }
    }

    @Nested
    class ImpossiblePositions {
        // The ledger can never be in these states (INT-5, and the lock in Ledger.Repayment-5).
        // If the repository ever reports one, something upstream is broken: fail loudly
        // instead of answering with a wrong figure.

        @Test
        void paidCannotExceedTheAmount() {                                      // INT-5
            assertThatThrownBy(() -> new LoanPosition(10_000, 10_001, 0))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void waitingCannotExceedWhatIsOwed() {
            assertThatThrownBy(() -> new LoanPosition(10_000, 4_000, 6_001))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void noFigureCanBeNegativeAndALoanHasAnAmount() {
            assertThatThrownBy(() -> new LoanPosition(0, 0, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new LoanPosition(10_000, -1, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new LoanPosition(10_000, 0, -1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
