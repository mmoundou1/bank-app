package com.moundou.bank.ledger;

import com.moundou.bank.support.LedgerFixtures;
import com.moundou.bank.support.TestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDate;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.moundou.bank.support.LedgerFixtures.EUR;
import static com.moundou.bank.support.LedgerFixtures.USD;
import static com.moundou.bank.support.LedgerFixtures.XAF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Slow suite. The SQL behind the Dashboard (MB-15, MB-17): the five queries of section
 * 8.2 of its feature page (30572588), each against the rule rows of section 7 it
 * answers. This is the specification for BalanceQueries: when every test passes, the
 * queries are right.
 *
 * Ama is the viewer unless a test says otherwise. People and amounts follow the page's
 * worked examples (section 6). Dates are set after insertion with {@link #on}, since
 * the order of each list depends on them.
 */
class BalanceQueriesIT {

    private static JdbcClient jdbc;
    private LedgerFixtures ledger;
    private TransactionRepository repository;
    private BalanceQueries queries;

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
        repository = ledger.repository();
        queries = new BalanceQueries(jdbc);
        ama = ledger.member("Ama");
        ben = ledger.member("Ben");
        chloe = ledger.member("Chloé");
        dan = ledger.member("Dan");
        eve = ledger.member("Eve");
        frank = ledger.member("Frank");
        gina = ledger.member("Gina");
    }

    // ---- 1. netPositions: Home's net lines (7.5) ------------------------------------

    @Nested
    class Q1_NetPositions {

        @Test
        void noRecordsAtAllGivesNoLines() {                                        // Q1.1, N1, T-Net-1b
            assertThat(queries.netPositions(ama)).isEmpty();
        }

        @Test
        void onlyPendingDeclinedAndCancelledRecordsGiveNoLines() {                 // Q1.2, C2, N1
            ledger.loan(ama, ben, 500, USD);
            ledger.decline(ledger.loan(ben, ama, 600, USD));
            ledger.cancel(ledger.loan(ama, chloe, 700, XAF));

            assertThat(queries.netPositions(ama)).isEmpty();
        }

        @Test
        void approvedLendsMinusApprovedBorrows() {                                 // Q1.3, C1, T-Net-1a
            ledger.approvedLoan(ama, ben, 10_000, USD);
            ledger.approvedLoan(ama, chloe, 5_000, USD);
            ledger.approvedLoan(dan, ama, 3_000, USD);

            assertThat(queries.netPositions(ama)).containsExactly(new NetLine(USD, 12_000));
        }

        @Test
        void pendingAndDeclinedRecordsDoNotMoveTheFigure() {                       // Q1.4, C2, T-Net-2a
            ledger.approvedLoan(ama, ben, 10_000, USD);
            ledger.approvedLoan(ama, chloe, 5_000, USD);
            ledger.approvedLoan(dan, ama, 3_000, USD);
            ledger.loan(ama, ben, 50_000, USD);
            ledger.decline(ledger.loan(ama, ben, 20_000, USD));

            assertThat(queries.netPositions(ama)).containsExactly(new NetLine(USD, 12_000));
        }

        @Test
        void oneLinePerCurrencyByCurrencyCodeNeverSummedAcross() {                 // Q1.5, N3, N4, T-Net-1c
            example1();

            assertThat(queries.netPositions(ama)).containsExactly(
                    new NetLine(EUR, -1_500),
                    new NetLine(USD, 3_000),
                    new NetLine(XAF, 10_000));
        }

        @Test
        void aCurrencyThatAddsUpToZeroStillHasItsLine() {                          // Q1.6, N5
            UUID borrowed = ledger.approvedLoan(eve, ama, 2_500, USD);
            ledger.approve(ledger.repayment(borrowed));

            assertThat(queries.netPositions(ama)).containsExactly(new NetLine(USD, 0));
        }

        @Test
        void anApprovedCorrectionCancelsItsLoan() {                                // Q1.7, C1
            UUID lent = ledger.approvedLoan(ama, ben, 1_200, USD);
            ledger.approve(ledger.correction(lent));

            assertThat(queries.netPositions(ama)).containsExactly(new NetLine(USD, 0));
        }

        @Test
        void aPendingCorrectionChangesNothingYet() {                               // Q1.7, C2
            UUID lent = ledger.approvedLoan(ama, ben, 1_200, USD);
            ledger.correction(lent);

            assertThat(queries.netPositions(ama)).containsExactly(new NetLine(USD, 1_200));
        }

        @Test
        void otherMembersRecordsBetweenThemselvesAreNotTheViewers() {              // Q1.8, SEC-2
            ledger.approvedLoan(ben, chloe, 4_000, USD);

            assertThat(queries.netPositions(ama)).isEmpty();
            assertThat(queries.netPositions(ben)).containsExactly(new NetLine(USD, 4_000));
        }
    }

    // ---- 2. activeLoans: Home's active loans (7.2) ----------------------------------

    @Nested
    class Q2_ActiveLoans {

        @Test
        void onlyOutstandingLoansAreListed() {                                     // Q2.1, L1-L3, T-Net-3b
            UUID made = ledger.approvedLoan(ama, ben, 1_000, USD);
            UUID received = ledger.approvedLoan(chloe, ama, 400, USD);
            UUID waiting = ledger.approvedLoan(dan, ama, 300, USD);
            ledger.repayment(waiting);
            UUID settled = ledger.approvedLoan(ama, eve, 700, USD);
            ledger.approve(ledger.repayment(settled));
            UUID reversed = ledger.approvedLoan(ama, ben, 900, USD);
            ledger.approve(ledger.correction(reversed));
            ledger.loan(ama, ben, 50, USD);
            ledger.decline(ledger.loan(ama, ben, 60, USD));
            ledger.cancel(ledger.loan(ama, ben, 70, USD));

            List<ActiveLoan> loans = queries.activeLoans(ama);

            assertThat(loans).extracting(ActiveLoan::transactionId)
                    .containsExactlyInAnyOrder(made, received, waiting);
            long madeMinusReceived = loans.stream()
                    .mapToLong(l -> l.viewerIsLender() ? l.amountMinor() : -l.amountMinor()).sum();
            assertThat(queries.netPositions(ama)).containsExactly(new NetLine(USD, madeMinusReceived));
        }

        @Test
        void aLoanWhoseRepaymentWasUndoneIsOutstandingAgain() {                    // Q2.2, lifecycle L2
            UUID lent = ledger.approvedLoan(ben, ama, 2_000, USD);
            UUID repaid = ledger.approve(ledger.repayment(lent));
            ledger.approve(ledger.correction(repaid));

            assertThat(queries.activeLoans(ama)).extracting(ActiveLoan::transactionId).containsExactly(lent);
        }

        @Test
        void aLoanWithACorrectionStillPendingIsStillListed() {                     // Q2.3, C2
            UUID lent = ledger.approvedLoan(ama, ben, 1_200, USD);
            ledger.correction(lent);

            assertThat(queries.activeLoans(ama)).extracting(ActiveLoan::transactionId).containsExactly(lent);
        }

        @Test
        void eachLoanCarriesWhoTheOtherPersonIsAndWhichSideTheViewerIsOn() {
            UUID lent = on(3, 10, ledger.approvedLoan(ama, ben, 5_000, USD));

            assertThat(queries.activeLoans(ama)).containsExactly(new ActiveLoan(
                    lent, USD, 5_000, LocalDate.of(2026, 10, 3), true, ben, "Ben", true, false, 5_000, 0));
            assertThat(queries.activeLoans(ben)).containsExactly(new ActiveLoan(
                    lent, USD, 5_000, LocalDate.of(2026, 10, 3), false, ama, "Ama", true, false, 5_000, 0));
        }

        @Test
        void aBorrowerSeesThatTheirLenderIsDeactivated() {                         // Q2.4, L5
            UUID borrowed = ledger.approvedLoan(frank, ama, 5_000, XAF);
            deactivate(frank);

            assertThat(queries.activeLoans(ama))
                    .extracting(ActiveLoan::transactionId, ActiveLoan::lenderActive, ActiveLoan::repaymentWaiting)
                    .containsExactly(tuple(borrowed, false, false));
        }

        @Test
        void aBorrowerSeesThatTheirRepaymentIsWaiting() {                          // Q2.5, L6
            UUID borrowed = ledger.approvedLoan(ben, ama, 2_000, USD);
            ledger.repayment(borrowed);

            assertThat(queries.activeLoans(ama))
                    .extracting(ActiveLoan::transactionId, ActiveLoan::lenderActive, ActiveLoan::repaymentWaiting)
                    .containsExactly(tuple(borrowed, true, true));
        }

        @Test
        void aBorrowerCanStillRepayWhileSomethingIsLeftFreeToPay() {               // L7 with a repayment waiting (SRS 1.20)
            UUID borrowed = ledger.approvedLoan(ben, ama, 2_000, USD);
            ledger.repayment(borrowed, 500, USD);

            assertThat(queries.activeLoans(ama))
                    .extracting(ActiveLoan::transactionId, ActiveLoan::repaymentWaiting)
                    .containsExactly(tuple(borrowed, false));

            assertThat(queries.activeLoans(ama))
                    .extracting(ActiveLoan::amountMinor, ActiveLoan::owedMinor, ActiveLoan::waitingMinor)
                    .containsExactly(tuple(2_000L, 2_000L, 500L));

            ledger.repayment(borrowed, 1_500, USD);                                // now everything left is waiting: L6
            assertThat(queries.activeLoans(ama))
                    .extracting(ActiveLoan::transactionId, ActiveLoan::repaymentWaiting)
                    .containsExactly(tuple(borrowed, true));
        }

        @Test
        void aLoanPaidInPartIsStillActive() {                                      // L2 only once paid in full (SRS 1.20)
            UUID borrowed = ledger.approvedLoan(ben, ama, 2_000, USD);
            ledger.approve(ledger.repayment(borrowed, 500, USD));
            assertThat(queries.activeLoans(ama)).extracting(ActiveLoan::transactionId).containsExactly(borrowed);
            assertThat(queries.activeLoans(ama)).extracting(ActiveLoan::owedMinor).containsExactly(1_500L);

            ledger.approve(ledger.repayment(borrowed, 1_500, USD));
            assertThat(queries.activeLoans(ama)).isEmpty();
        }

        @Test
        void aDeclinedRepaymentIsNotWaiting() {                                    // L7 again after a decline
            UUID borrowed = ledger.approvedLoan(ben, ama, 2_000, USD);
            ledger.decline(ledger.repayment(borrowed));

            assertThat(queries.activeLoans(ama))
                    .extracting(ActiveLoan::transactionId, ActiveLoan::repaymentWaiting)
                    .containsExactly(tuple(borrowed, false));
        }

        @Test
        void aLenderWhoIsActiveLendingToADeactivatedBorrowerIsTheActiveLender() {  // Q2.6, L4
            UUID lent = ledger.approvedLoan(ama, frank, 5_000, XAF);
            deactivate(frank);

            assertThat(queries.activeLoans(ama))
                    .extracting(ActiveLoan::transactionId, ActiveLoan::viewerIsLender, ActiveLoan::lenderActive)
                    .containsExactly(tuple(lent, true, true));
        }

        @Test
        void orderedByCurrencyCodeThenOldestFirst() {                              // Q2.7, Example 1
            Example1 e = example1();

            assertThat(queries.activeLoans(ama)).extracting(ActiveLoan::transactionId)
                    .containsExactly(e.borrowedFromDan, e.lentBen50, e.borrowedFromBen20, e.lentChloe);
        }

        @Test
        void onTheSameDayByTheOtherPersonsNameWhateverItsCapitals() {              // Q2.8, decided 2026-12-01
            // "dan" is typed in lower case: sorted as written (byte order), it would
            // come after "Eve"; by lower(display_name), it comes before.
            UUID lowerDan = ledger.member("dan");
            UUID toEve = on(3, 10, ledger.approvedLoan(ama, eve, 100, USD));
            UUID toChloe = on(3, 10, ledger.approvedLoan(ama, chloe, 100, USD));
            UUID toLowerDan = on(3, 10, ledger.approvedLoan(ama, lowerDan, 100, USD));
            UUID toBen = on(3, 10, ledger.approvedLoan(ama, ben, 100, USD));

            assertThat(queries.activeLoans(ama)).extracting(ActiveLoan::otherName)
                    .containsExactly("Ben", "Chloé", "dan", "Eve");
            assertThat(queries.activeLoans(ama)).extracting(ActiveLoan::transactionId)
                    .containsExactly(toBen, toChloe, toLowerDan, toEve);
        }

        @Test
        void identicalLoansFallBackToTransactionIdTheSameOnEveryLoad() {           // Q2.9, Example 1's tie
            UUID first = on(3, 10, ledger.approvedLoan(ama, ben, 1_000, USD));
            UUID second = on(3, 10, ledger.approvedLoan(ama, ben, 1_000, USD));
            List<UUID> byId = List.of(first, second).stream().sorted(BalanceQueriesIT::postgresOrder).toList();

            for (int load = 0; load < 5; load++) {
                assertThat(queries.activeLoans(ama)).extracting(ActiveLoan::transactionId)
                        .as("load %d", load).containsExactlyElementsOf(byId);
            }
        }

        @Test
        void agreesWithTheRepaymentFormOnWhatIsOutstanding() {                     // Q2.10, 8.2 "can't drift"
            UUID owedToBen = ledger.approvedLoan(ben, ama, 1_000, USD);
            UUID owedToDan = ledger.approvedLoan(dan, ama, 300, EUR);
            ledger.repayment(owedToDan);                                           // waiting: not on the form
            UUID owedToFrank = ledger.approvedLoan(frank, ama, 5_000, XAF);
            deactivate(frank);                                                     // the form's rules decide that one
            UUID repaidThenUndone = ledger.approvedLoan(chloe, ama, 800, USD);
            ledger.approve(ledger.correction(ledger.approve(ledger.repayment(repaidThenUndone))));
            UUID settled = ledger.approvedLoan(eve, ama, 2_500, USD);
            ledger.approve(ledger.repayment(settled));
            UUID reversed = ledger.approvedLoan(eve, ama, 900, USD);
            ledger.approve(ledger.correction(reversed));
            ledger.approvedLoan(ama, ben, 4_000, USD);                             // Ama is the lender: not on her form

            List<UUID> homeOffersRepay = queries.activeLoans(ama).stream()
                    .filter(l -> !l.viewerIsLender() && !l.repaymentWaiting())
                    .map(ActiveLoan::transactionId).toList();
            List<UUID> formOffers = repository.outstandingLoansOwedBy(ama).stream()
                    .map(LedgerTransaction::id).toList();

            assertThat(homeOffersRepay).containsExactlyInAnyOrderElementsOf(formOffers)
                    .containsExactlyInAnyOrder(owedToBen, owedToFrank, repaidThenUndone);
        }
    }

    // ---- 3. pairBalances: People (7.3) ----------------------------------------------

    @Nested
    class Q3_PairBalances {

        @Test
        void someoneWithOnlyPendingRecordsHasNoLine() {                            // Q3.1, P1
            ledger.loan(gina, ama, 1_000, EUR);
            ledger.decline(ledger.loan(gina, ama, 2_000, EUR));

            assertThat(queries.pairBalances(ama)).isEmpty();
        }

        @Test
        void example2InPeopleOrder() {                                             // Q3.2, P2, P4-P6
            example2();

            assertThat(queries.pairBalances(ama))
                    .extracting(PairBalance::currency, PairBalance::otherName, BalanceQueriesIT::fromAmasSide,
                            PairBalance::otherActive)
                    .containsExactly(
                            tuple(EUR, "Dan", -1_500L, true),
                            tuple(USD, "Ben", 3_000L, true),
                            tuple(USD, "Eve", 0L, true),
                            tuple(XAF, "Chloé", 10_000L, true),
                            tuple(XAF, "Frank", 5_000L, false));
        }

        @Test
        void aDeactivatedMemberAtZeroHasNoLine() {                                 // Q3.3, P3, T-Cpty-1b
            UUID lent = ledger.approvedLoan(ama, frank, 5_000, XAF);
            ledger.approve(ledger.repayment(lent));
            deactivate(frank);

            assertThat(queries.pairBalances(ama)).isEmpty();
        }

        @Test
        void aDeactivatedMemberNotAtZeroHasALineMarkedNotActive() {                // Q3.4, P2, T-Cpty-1b
            ledger.approvedLoan(frank, ama, 5_000, XAF);
            deactivate(frank);

            assertThat(queries.pairBalances(ama))
                    .extracting(PairBalance::otherId, BalanceQueriesIT::fromAmasSide, PairBalance::otherActive)
                    .containsExactly(tuple(frank, -5_000L, false));
        }

        @Test
        void anActiveMemberAtZeroStillHasALine() {                                 // P6: even is not missing
            UUID lent = ledger.approvedLoan(ama, eve, 2_500, USD);
            ledger.approve(ledger.correction(lent));

            assertThat(queries.pairBalances(ama))
                    .extracting(PairBalance::otherId, BalanceQueriesIT::fromAmasSide)
                    .containsExactly(tuple(eve, 0L));
        }

        @Test
        void withinACurrencyLargestFirstWhicheverWayItRuns() {                     // Q3.5, decided 2026-11-23
            // pair_net stores each balance from the lower member id's side, and ids are
            // random, so a sort on the stored sign would pass or fail by chance. Two
            // viewers with fixed ids, one always member_a and one always member_b, make
            // a sort on anything but the size fail every time.
            for (UUID viewer : List.of(memberWithId("Ama", LOWEST_ID), memberWithId("Zoe", HIGHEST_ID))) {
                ledger.approvedLoan(dan, viewer, 5_000, USD);                      // the viewer owes Dan $50
                ledger.approvedLoan(viewer, ben, 3_000, USD);                      // Ben owes the viewer $30
                ledger.approvedLoan(viewer, chloe, 4_000, USD);                    // Chloé owes the viewer $40

                assertThat(queries.pairBalances(viewer)).extracting(PairBalance::otherName)
                        .as("viewer %s", viewer).containsExactly("Dan", "Chloé", "Ben");
            }
        }

        @Test
        void equalAmountsByNameWhateverItsCapitals() {                             // Q3.6, decided 2026-12-01
            UUID lowerDan = ledger.member("dan");
            ledger.approvedLoan(ama, eve, 3_000, USD);
            ledger.approvedLoan(chloe, ama, 3_000, USD);
            ledger.approvedLoan(ama, lowerDan, 3_000, USD);
            ledger.approvedLoan(ama, ben, 3_000, USD);

            assertThat(queries.pairBalances(ama)).extracting(PairBalance::otherName)
                    .containsExactly("Ben", "Chloé", "dan", "Eve");
        }

        @Test
        void onePersonInTwoCurrenciesHasTwoLines() {                               // Q3.7, T-Cpty-1a
            ledger.approvedLoan(ama, ben, 3_000, USD);
            ledger.approvedLoan(ben, ama, 2_000, XAF);

            assertThat(queries.pairBalances(ama))
                    .extracting(PairBalance::currency, PairBalance::otherId, BalanceQueriesIT::fromAmasSide)
                    .containsExactly(tuple(USD, ben, 3_000L), tuple(XAF, ben, -2_000L));
        }

        @Test
        void bothMembersOfAPairSeeOppositeAmounts() {                              // Q3.8, 8.3
            ledger.approvedLoan(ama, ben, 5_000, USD);
            ledger.approvedLoan(ben, ama, 2_000, USD);

            PairBalance amasLine = queries.pairBalances(ama).get(0);
            PairBalance bensLine = queries.pairBalances(ben).get(0);

            assertThat(amasLine.viewerIsMemberA()).isNotEqualTo(bensLine.viewerIsMemberA());
            assertThat(viewerSide(amasLine)).isEqualTo(3_000);
            assertThat(viewerSide(bensLine)).isEqualTo(-3_000);
            assertThat(amasLine.otherId()).isEqualTo(ben);
            assertThat(bensLine.otherId()).isEqualTo(ama);
        }

        @Test
        void theLinesOfEachCurrencyAddUpToHomesNetLine() {                         // Q3.9, T-Cpty-1b
            example2();
            UUID lent = ledger.approvedLoan(ama, frank, 1_000, EUR);               // and a deactivated member at zero
            ledger.approve(ledger.correction(lent));

            Map<Currency, Long> peopleTotals = new HashMap<>();
            for (PairBalance line : queries.pairBalances(ama)) {
                peopleTotals.merge(line.currency(), viewerSide(line), Long::sum);
            }
            Map<Currency, Long> homeLines = new HashMap<>();
            for (NetLine line : queries.netPositions(ama)) {
                homeLines.put(line.currency(), line.netMinor());
            }
            assertThat(peopleTotals).isEqualTo(homeLines);
        }
    }

    // ---- 4. sharesApprovedRecord: who may open /people/{id} (7.4) -------------------

    @Nested
    class Q4_SharesApprovedRecord {

        @Test
        void anIdThatDoesNotExist() {                                              // Q4.1, A1
            ledger.approvedLoan(ama, ben, 1_000, USD);

            assertThat(queries.sharesApprovedRecord(ama, UUID.randomUUID())).isFalse();
        }

        @Test
        void theViewerThemself() {                                                 // Q4.2, A2
            ledger.approvedLoan(ama, ben, 1_000, USD);

            assertThat(queries.sharesApprovedRecord(ama, ama)).isFalse();
        }

        @Test
        void someoneWithOnlyPendingDeclinedOrCancelledRecords() {                  // Q4.3, A3
            ledger.loan(gina, ama, 1_000, EUR);
            ledger.decline(ledger.loan(ama, dan, 1_000, USD));
            ledger.cancel(ledger.loan(chloe, ama, 1_000, XAF));

            assertThat(queries.sharesApprovedRecord(ama, gina)).isFalse();
            assertThat(queries.sharesApprovedRecord(ama, dan)).isFalse();
            assertThat(queries.sharesApprovedRecord(ama, chloe)).isFalse();
        }

        @Test
        void someoneWithAnOpenBalanceActiveOrDeactivated() {                       // Q4.4, A4
            ledger.approvedLoan(ama, ben, 1_000, USD);
            ledger.approvedLoan(ama, frank, 5_000, XAF);
            deactivate(frank);

            assertThat(queries.sharesApprovedRecord(ama, ben)).isTrue();
            assertThat(queries.sharesApprovedRecord(ama, frank)).isTrue();
        }

        @Test
        void someoneAtZero() {                                                     // Q4.5, A5
            UUID borrowed = ledger.approvedLoan(eve, ama, 2_500, USD);
            ledger.approve(ledger.repayment(borrowed));

            assertThat(queries.sharesApprovedRecord(ama, eve)).isTrue();
        }

        @Test
        void aDeactivatedMemberAtZeroInEveryCurrency() {                           // Q4.6, A6
            UUID lent = ledger.approvedLoan(ama, frank, 5_000, XAF);
            ledger.approve(ledger.repayment(lent));
            deactivate(frank);

            assertThat(queries.sharesApprovedRecord(ama, frank)).isTrue();
        }

        @Test
        void recordsBetweenTwoOtherMembersGiveAThirdNothing() {                   // Q4.7, SEC-2
            ledger.approvedLoan(ama, ben, 1_000, USD);

            assertThat(queries.sharesApprovedRecord(chloe, ben)).isFalse();
            assertThat(queries.sharesApprovedRecord(ben, ama)).as("and it works from either side").isTrue();
        }
    }

    // ---- 5. approvedRecordsBetween: the person screen (Example 3) ------------------

    @Nested
    class Q5_ApprovedRecordsBetween {

        @Test
        void example3OldestFirstBeforeViewerSideMovesTheCorrection() {             // Q5.1, T-Cpty-2a
            Example3 e = example3();

            assertThat(queries.approvedRecordsBetween(ama, ben)).extracting(LedgerTransaction::id)
                    .containsExactly(e.lent12, e.lent50, e.undo12, e.borrowed20);
        }

        @Test
        void pendingDeclinedAndCancelledRecordsAreNotListed() {                    // Q5.2, C2
            Example3 e = example3();
            ledger.decline(ledger.loan(ben, ama, 700, USD));
            ledger.cancel(ledger.loan(ama, ben, 800, USD));

            assertThat(queries.approvedRecordsBetween(ama, ben)).extracting(LedgerTransaction::id)
                    .doesNotContain(e.pending5).hasSize(4);
        }

        @Test
        void everyKindInBothDirectionsIsListed() {                                 // Q5.3
            UUID lent = on(1, 10, ledger.approvedLoan(ama, ben, 1_000, USD));
            UUID borrowed = on(2, 10, ledger.approvedLoan(ben, ama, 400, USD));
            UUID repaid = on(3, 10, ledger.approve(ledger.repayment(borrowed)));
            UUID undoneRepayment = on(4, 10, ledger.approve(ledger.correction(repaid)));

            assertThat(queries.approvedRecordsBetween(ama, ben)).extracting(LedgerTransaction::id)
                    .containsExactly(lent, borrowed, repaid, undoneRepayment);
            assertThat(queries.approvedRecordsBetween(ben, ama)).extracting(LedgerTransaction::id)
                    .as("the same records from Ben's side").containsExactly(lent, borrowed, repaid, undoneRepayment);
        }

        @Test
        void recordsWithSomeoneElseAreNotListed() {                                // Q5.4, SEC-2
            UUID withBen = ledger.approvedLoan(ama, ben, 1_000, USD);
            ledger.approvedLoan(ama, chloe, 2_000, USD);
            ledger.approvedLoan(ben, chloe, 3_000, USD);

            assertThat(queries.approvedRecordsBetween(ama, ben)).extracting(LedgerTransaction::id)
                    .containsExactly(withBen);
        }

        @Test
        void groupedByCurrencyCodeThenOldestFirst() {                              // decided 2026-12-01
            UUID xafEarly = on(1, 9, ledger.approvedLoan(ama, ben, 10_000, XAF));
            UUID usdLate = on(10, 10, ledger.approvedLoan(ben, ama, 2_000, USD));
            UUID eur = on(20, 10, ledger.approvedLoan(ama, ben, 1_500, EUR));
            UUID usdEarly = on(3, 10, ledger.approvedLoan(ama, ben, 5_000, USD));

            assertThat(queries.approvedRecordsBetween(ama, ben)).extracting(LedgerTransaction::id)
                    .containsExactly(eur, usdEarly, usdLate, xafEarly);
        }

        @Test
        void sameDayRecordsKeepTheSameOrderOnEveryLoad() {
            UUID first = on(3, 10, ledger.approvedLoan(ama, ben, 1_000, USD));
            UUID second = on(3, 10, ledger.approvedLoan(ama, ben, 1_000, USD));
            List<UUID> once = queries.approvedRecordsBetween(ama, ben).stream().map(LedgerTransaction::id).toList();

            assertThat(once).containsExactlyInAnyOrder(first, second);
            for (int load = 0; load < 5; load++) {
                assertThat(queries.approvedRecordsBetween(ama, ben)).extracting(LedgerTransaction::id)
                        .containsExactlyElementsOf(once);
            }
        }

        @Test
        void theRecordsOfEachCurrencyAddUpToThePeopleLine() {                      // Q5.5, Example 3's check
            example3();
            ledger.approvedLoan(ben, ama, 2_000, XAF);

            Map<Currency, Long> fromRecords = new HashMap<>();
            for (LedgerTransaction t : queries.approvedRecordsBetween(ama, ben)) {
                long signed = t.creditor().equals(ama) ? t.amountMinor() : -t.amountMinor();
                fromRecords.merge(t.currency(), signed, Long::sum);
            }
            Map<Currency, Long> fromPeople = new HashMap<>();
            for (PairBalance line : queries.pairBalances(ama)) {
                fromPeople.put(line.currency(), viewerSide(line));
            }
            assertThat(fromRecords).isEqualTo(Map.of(USD, 3_000L, XAF, -2_000L)).isEqualTo(fromPeople);
        }
    }

    // ---- the zero-sum invariant, on the database (T-Int-7a) -------------------------

    @Test
    void memberNetSumsToZeroInEveryCurrency() {                                    // INT-7, T-Int-7a
        example2();
        UUID lent = ledger.approvedLoan(ben, chloe, 777, EUR);
        ledger.approve(ledger.correction(lent));
        UUID borrowed = ledger.approvedLoan(dan, eve, 1_234, XAF);
        ledger.approve(ledger.correction(ledger.approve(ledger.repayment(borrowed))));
        ledger.decline(ledger.loan(gina, frank, 999, USD));

        List<Long> sums = jdbc.sql("SELECT SUM(net_minor) FROM member_net GROUP BY currency")
                .query(Long.class).list();
        assertThat(sums).hasSize(3).containsOnly(0L);
    }

    // ---- the worked examples, as rows -----------------------------------------------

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

    record Example3(UUID lent12, UUID undo12, UUID lent50, UUID borrowed20, UUID pending5) { }

    /** Section 6, Example 3: Ama and Ben only. */
    private Example3 example3() {
        UUID lent12 = on(1, 10, ledger.approvedLoan(ama, ben, 1_200, USD));
        UUID lent50 = on(3, 10, ledger.approvedLoan(ama, ben, 5_000, USD));
        UUID undo12 = on(4, 10, ledger.approve(ledger.correction(lent12)));
        UUID borrowed20 = on(10, 10, ledger.approvedLoan(ben, ama, 2_000, USD));
        UUID pending5 = ledger.loan(ama, ben, 500, USD);
        return new Example3(lent12, undo12, lent50, borrowed20, pending5);
    }

    // ---- helpers ----------------------------------------------------------------------

    /** Sets a row's transaction date to that day of that month of 2026. Returns the id. */
    private UUID on(int day, int month, UUID transactionId) {
        jdbc.sql("UPDATE transaction SET transaction_date = :d WHERE transaction_id = :id")
                .param("d", LocalDate.of(2026, month, day)).param("id", transactionId).update();
        return transactionId;
    }

    static final UUID LOWEST_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    static final UUID HIGHEST_ID = UUID.fromString("ffffffff-ffff-ffff-ffff-fffffffffffe");

    /** A member with a chosen id, so a test can fix which side of pair_net they are on. */
    private UUID memberWithId(String name, UUID id) {
        jdbc.sql("""
                INSERT INTO member (member_id, idp_subject, email, display_name, time_zone, role)
                VALUES (:id, :subject, :email, :name, 'Africa/Douala', 'family_member')
                """)
                .param("id", id).param("subject", "google-" + id)
                .param("email", name.toLowerCase() + "-" + id + "@example.com").param("name", name)
                .update();
        return id;
    }

    private void deactivate(UUID member) {
        jdbc.sql("UPDATE member SET status = 'deactivated' WHERE member_id = :id").param("id", member).update();
    }

    /** The balance on the viewer's side, as the service will turn it (8.3). */
    private static long viewerSide(PairBalance line) {
        return ViewerSide.balance(line.aNetMinor(), line.viewerIsMemberA());
    }

    private static long fromAmasSide(PairBalance line) {
        return viewerSide(line);
    }

    /** Postgres compares uuids byte by byte, which is the order of their text form; Java's compareTo is not. */
    private static int postgresOrder(UUID a, UUID b) {
        return a.toString().compareTo(b.toString());
    }
}
