package com.moundou.bank.ledger;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fast suite. The two pure steps of the Dashboard (MB-15, MB-17), as specified on its
 * feature page (30572588): section 8.3 and Example 3. This is the specification for
 * ViewerSide: when every test passes, both steps are right.
 *
 * Job 1, ViewerSide.balance(aNetMinor, viewerIsMemberA): a pair_net amount is from
 * member_a's side; turn it to the viewer's side (positive: they owe you). The sign is
 * flipped because of whose side the number is from, never because it is negative.
 *
 * Job 2, ViewerSide.placeCorrections(oldestFirst): the approved records between two
 * people, in the query's order; each correction moves to directly under the record it
 * undoes, everything else keeps its place. A correction whose target is not in the
 * list is a bug, so it stops with an IllegalStateException rather than show a screen
 * whose lines don't add up to its balance.
 *
 * Rows are built by hand; nothing touches a database.
 */
class ViewerSideTests {

    static final UUID AMA = UUID.randomUUID();
    static final UUID BEN = UUID.randomUUID();
    static final UUID EVE = UUID.randomUUID();
    static final Currency USD = Currency.getInstance("USD");

    static final boolean VIEWER_IS_MEMBER_A = true;
    static final boolean VIEWER_IS_MEMBER_B = false;

    // ---- Job 1: a balance from the viewer's side (8.3) -----------------------------

    @Nested
    class Job1_TheViewersSide {

        @Test
        void memberAKeepsTheAmountAsStored() {                                     // V1: Ben, Ama, USD, +3000; Ben views
            assertThat(ViewerSide.balance(3000, VIEWER_IS_MEMBER_A)).isEqualTo(3000);
        }

        @Test
        void memberBSeesTheSignFlipped() {                                         // V2: the same row; Ama views
            assertThat(ViewerSide.balance(3000, VIEWER_IS_MEMBER_B)).isEqualTo(-3000);
        }

        @Test
        void aNegativeAmountStaysNegativeForMemberA() {                            // V3: Ama, Dan, EUR, -1500; Ama views
            // Flipping because the number is negative would turn this into +1500:
            // "Dan owes you €15", the wrong way round.
            assertThat(ViewerSide.balance(-1500, VIEWER_IS_MEMBER_A)).isEqualTo(-1500);
        }

        @Test
        void aNegativeAmountFlipsForMemberB() {                                    // V4: the same row; Dan views
            assertThat(ViewerSide.balance(-1500, VIEWER_IS_MEMBER_B)).isEqualTo(1500);
        }

        @Test
        void zeroIsZeroFromEitherSide() {                                          // V5: Ama, Eve, USD, 0
            assertThat(ViewerSide.balance(0, VIEWER_IS_MEMBER_A)).isZero();
            assertThat(ViewerSide.balance(0, VIEWER_IS_MEMBER_B)).isZero();
        }

        @Test
        void theTwoMembersAnswersAlwaysAddUpToZero() {                             // V6, INT-7 for one pair
            for (long amount : new long[] {1, -1, 3000, -1500, 0, 999_999_999L, -999_999_999L}) {
                long memberA = ViewerSide.balance(amount, VIEWER_IS_MEMBER_A);
                long memberB = ViewerSide.balance(amount, VIEWER_IS_MEMBER_B);
                assertThat(memberA + memberB).as("amount %d", amount).isZero();
            }
        }
    }

    // ---- Job 2: each correction under what it undoes (Example 3) -------------------

    @Nested
    class Job2_CorrectionsUnderWhatTheyUndo {

        @Test
        void withNoCorrectionsTheOrderIsUnchanged() {                               // R1
            LedgerTransaction lent50 = loan(AMA, BEN, 5000, 3);
            LedgerTransaction borrowed20 = loan(BEN, AMA, 2000, 10);

            assertThat(ViewerSide.placeCorrections(List.of(lent50, borrowed20)))
                    .containsExactly(lent50, borrowed20);
        }

        @Test
        void aCorrectionMovesUpToDirectlyUnderItsTarget() {                        // R2: Example 3, T-Cpty-2a
            LedgerTransaction lent12 = loan(AMA, BEN, 1200, 1);
            LedgerTransaction lent50 = loan(AMA, BEN, 5000, 3);
            LedgerTransaction undo12 = correctionOf(lent12, 4);
            LedgerTransaction borrowed20 = loan(BEN, AMA, 2000, 10);

            assertThat(ViewerSide.placeCorrections(List.of(lent12, lent50, undo12, borrowed20)))
                    .containsExactly(lent12, undo12, lent50, borrowed20);
        }

        @Test
        void anUndoneRepaymentHasItsCorrectionUnderTheRepaymentNotTheLoan() {     // R3
            LedgerTransaction borrowed25 = loan(EVE, AMA, 2500, 2);
            LedgerTransaction repaid25 = repaymentOf(borrowed25, 15);
            LedgerTransaction undoRepayment = correctionOf(repaid25, 20);

            assertThat(ViewerSide.placeCorrections(List.of(borrowed25, repaid25, undoRepayment)))
                    .containsExactly(borrowed25, repaid25, undoRepayment);
        }

        @Test
        void twoUndoneRecordsEachGetTheirOwnCorrection() {                          // R4
            LedgerTransaction a = loan(AMA, BEN, 1000, 1);
            LedgerTransaction b = loan(AMA, BEN, 2000, 2);
            LedgerTransaction undoB = correctionOf(b, 5);
            LedgerTransaction undoA = correctionOf(a, 6);

            assertThat(ViewerSide.placeCorrections(List.of(a, b, undoB, undoA)))
                    .containsExactly(a, undoA, b, undoB);
        }

        @Test
        void aSameDayCorrectionStillGoesDirectlyUnderItsTarget() {                 // R5
            // The query orders same-day rows by transaction id, and ids are random, so
            // another record can land between a correction and its target.
            LedgerTransaction lent12 = loan(AMA, BEN, 1200, 4);
            LedgerTransaction lent50 = loan(AMA, BEN, 5000, 4);
            LedgerTransaction undo12 = correctionOf(lent12, 4);

            assertThat(ViewerSide.placeCorrections(List.of(lent12, lent50, undo12)))
                    .containsExactly(lent12, undo12, lent50);
        }

        @Test
        void aCorrectionListedBeforeItsTargetStillEndsUpUnderIt() {                // R5, the other way round
            LedgerTransaction lent12 = loan(AMA, BEN, 1200, 4);
            LedgerTransaction undo12 = correctionOf(lent12, 4);
            LedgerTransaction lent50 = loan(AMA, BEN, 5000, 4);

            assertThat(ViewerSide.placeCorrections(List.of(undo12, lent50, lent12)))
                    .containsExactly(lent50, lent12, undo12);
        }

        @Test
        void noRecordIsLostOrShownTwice() {                                        // R6
            LedgerTransaction a = loan(AMA, BEN, 1000, 1);
            LedgerTransaction b = loan(BEN, AMA, 700, 2);
            LedgerTransaction c = loan(AMA, BEN, 300, 3);
            LedgerTransaction undoA = correctionOf(a, 4);
            LedgerTransaction repaidB = repaymentOf(b, 5);
            LedgerTransaction undoRepaidB = correctionOf(repaidB, 6);
            List<LedgerTransaction> given = List.of(a, b, c, undoA, repaidB, undoRepaidB);

            List<LedgerTransaction> placed = ViewerSide.placeCorrections(given);

            assertThat(placed).hasSize(given.size()).containsExactlyInAnyOrderElementsOf(given);
            assertThat(placed).containsExactly(a, undoA, b, c, repaidB, undoRepaidB);
        }

        @Test
        void anEmptyListStaysEmpty() {
            assertThat(ViewerSide.placeCorrections(List.of())).isEmpty();
        }

        @Test
        void theListGivenIsNotChanged() {
            // The service may still hold the query's list; reordering it in place would
            // surprise whoever reads it next.
            LedgerTransaction lent12 = loan(AMA, BEN, 1200, 1);
            LedgerTransaction lent50 = loan(AMA, BEN, 5000, 3);
            LedgerTransaction undo12 = correctionOf(lent12, 4);
            List<LedgerTransaction> given = new ArrayList<>(List.of(lent12, lent50, undo12));

            ViewerSide.placeCorrections(given);

            assertThat(given).containsExactly(lent12, lent50, undo12);
        }

        @Test
        void aCorrectionWhoseTargetIsMissingStopsWithAnError() {                   // decided 2026-11-29
            // Can't happen with real data: an approved correction's target is an approved
            // record between the same two people. If it does, the person screen's lines
            // would not add up to its balance, so stop rather than show it.
            LedgerTransaction notInTheList = loan(AMA, BEN, 1200, 1);
            LedgerTransaction lent50 = loan(AMA, BEN, 5000, 3);
            LedgerTransaction orphan = correctionOf(notInTheList, 4);

            assertThatThrownBy(() -> ViewerSide.placeCorrections(List.of(lent50, orphan)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(orphan.id().toString())
                    .hasMessageContaining(notInTheList.id().toString());
        }
    }

    // ---- rows, built by hand --------------------------------------------------------

    /** {@code lender} lent {@code borrower} on that day of October 2026. */
    static LedgerTransaction loan(UUID lender, UUID borrower, long amountMinor, int dayOfOctober) {
        return row(TransactionKind.LOAN, lender, borrower, amountMinor, dayOfOctober, null, null);
    }

    /** The borrower pays it back: on a repayment the borrower is the creditor (D2). */
    static LedgerTransaction repaymentOf(LedgerTransaction loan, int dayOfOctober) {
        return row(TransactionKind.REPAYMENT, loan.debtor(), loan.creditor(), loan.amountMinor(), dayOfOctober,
                loan.id(), null);
    }

    /** Undoes {@code target}: same amount, its parties swapped. */
    static LedgerTransaction correctionOf(LedgerTransaction target, int dayOfOctober) {
        return row(TransactionKind.COMPENSATING, target.debtor(), target.creditor(), target.amountMinor(),
                dayOfOctober, null, target.id());
    }

    private static LedgerTransaction row(TransactionKind kind, UUID creditor, UUID debtor, long amountMinor,
                                         int dayOfOctober, UUID settles, UUID corrects) {
        return new LedgerTransaction(UUID.randomUUID(), kind, creditor, debtor, amountMinor, USD,
                LocalDate.of(2026, 10, dayOfOctober), null, TransactionStatus.APPROVED, null, creditor,
                Instant.now(), Instant.now(), settles, corrects, false, UUID.randomUUID());
    }
}