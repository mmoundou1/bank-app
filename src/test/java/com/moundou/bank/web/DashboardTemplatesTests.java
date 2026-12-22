package com.moundou.bank.web;

import com.moundou.bank.i18n.Formats;
import com.moundou.bank.identity.GoogleSignIn;
import com.moundou.bank.identity.SignedInMember;
import com.moundou.bank.ledger.ActiveLoan;
import com.moundou.bank.ledger.DashboardService.CurrencyGroup;
import com.moundou.bank.ledger.DashboardService.HomeLoan;
import com.moundou.bank.ledger.DashboardService.PersonLine;
import com.moundou.bank.ledger.DashboardService.PersonRecord;
import com.moundou.bank.ledger.DashboardService.PersonScreen;
import com.moundou.bank.ledger.HistoryDirection;
import com.moundou.bank.ledger.LedgerTransaction;
import com.moundou.bank.ledger.LoanAction;
import com.moundou.bank.ledger.NetLine;
import com.moundou.bank.ledger.TransactionKind;
import com.moundou.bank.ledger.TransactionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.moundou.bank.ledger.HistoryDirection.CORRECTION;
import static com.moundou.bank.ledger.HistoryDirection.YOU_BORROWED;
import static com.moundou.bank.ledger.HistoryDirection.YOU_LENT;
import static com.moundou.bank.ledger.HistoryDirection.YOU_REPAID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Fast suite. home.html, people.html, person.html and offline.html render each rule of the
 * Dashboard feature page (30572588) in the words of section 6: the net lines (7.5), the
 * active loans (7.2), People's lines (7.3), the person screen (Examples 3 to 5) and degraded
 * mode (7.6). A stand-in controller feeds each template the model its comment describes,
 * so this does not depend on DashboardController, whose own tests check it builds that
 * model.
 */
@WebMvcTest(DashboardTemplatesTests.Harness.class)
@Import({SecurityConfig.class, Formats.class, DashboardTemplatesTests.Harness.class})
class DashboardTemplatesTests {

    static final SignedInMember AMA = RolesAndProfileWebTests.MEMBER;
    static final Currency USD = Currency.getInstance("USD");
    static final Currency EUR = Currency.getInstance("EUR");
    static final Currency XAF = Currency.getInstance("XAF");
    static final UUID BEN = UUID.randomUUID();
    static final UUID DAN = UUID.randomUUID();
    static final UUID EVE = UUID.randomUUID();
    static final UUID CHLOE = UUID.randomUUID();
    static final UUID FRANK = UUID.randomUUID();

    @Controller
    static class Harness {
        static Map<String, Object> model = new HashMap<>();

        @GetMapping("/test/{view}")
        String render(@PathVariable String view, Model page) {
            page.addAllAttributes(model);
            return view;
        }
    }

    @Autowired MockMvc mvc;
    @MockBean GoogleSignIn googleSignIn;

    @BeforeEach
    void emptyModel() {
        Harness.model = new HashMap<>();
    }

    private String render(String view) throws Exception {
        return mvc.perform(get("/test/" + view).with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()
                .replace("&#39;", "'")                              // Thymeleaf escapes an apostrophe
                .replace('\u00a0', ' ').replace('\u202f', ' ');   // formatted amounts may use non-breaking spaces
    }

    /** The text of the first element carrying {@code cssClass} that contains {@code words}. */
    private static String elementWith(String page, String cssClass, String words) {
        int at = page.indexOf(words);
        assertThat(at).as("'%s' on the page", words).isNotNegative();
        int open = page.lastIndexOf("<", page.lastIndexOf("class=\"", at));
        return page.substring(open, page.indexOf(">", open) + 1);
    }

    // ---- Home: the net position (7.5) ----------------------------------------------------

    @Nested
    class HomeNet {

        private void home(boolean offline, List<NetLine> netLines) {
            Harness.model.put("displayName", offline ? null : "Ama");
            Harness.model.put("offline", offline);
            Harness.model.put("netLines", netLines);
            Harness.model.put("toDecide", offline ? null : List.of());
            Harness.model.put("waiting", offline ? null : List.of());
            Harness.model.put("names", offline ? null : Map.of());
            Harness.model.put("loans", offline ? null : List.of());
        }

        @Test
        void eachCurrencySaysWhichWayItRunsInWords() throws Exception {            // N3, N4, USE-3, Example 1
            home(false, List.of(new NetLine(EUR, -1_500), new NetLine(USD, 3_000), new NetLine(XAF, 10_000)));

            String page = render("home");

            assertThat(page).containsSubsequence("You owe €15.00", "You're owed $30.00", "You're owed FCFA10,000");
            // Only the net section is searched for a minus sign: the page also carries the
            // sign-out form's random CSRF token, which now and then contains "-1" (the
            // flaky failure first seen on PR #42's run, and again on 2026-12-22).
            int start = page.indexOf("<section id=\"net\">");
            assertThat(start).as("the net section").isNotNegative();
            String net = page.substring(start, page.indexOf("</section>", start));
            assertThat(net).doesNotContain("-1", "−");
            assertThat(page).doesNotContain("Offline", "all square");
        }

        @Test
        void aCurrencyThatAddsUpToZeroIsEvenAndMuted() throws Exception {          // N5
            home(false, List.of(new NetLine(USD, 0)));

            String page = render("home");

            assertThat(page).contains("You're even in USD").doesNotContain("$0.00");
            assertThat(elementWith(page, "muted", "You're even in USD")).contains("muted");
        }

        @Test
        void nothingApprovedYetIsTheAllSquareSentence() throws Exception {         // N1, T-Net-1b
            home(false, List.of());

            assertThat(render("home")).contains("You're all square: nothing approved yet.")
                    .doesNotContain("USD", "$", "Offline");
        }

        @Test
        void theSignedInNameShowsWhenItWasRead() throws Exception {                // decided 2026-12-03
            home(false, List.of());

            assertThat(render("home")).contains("Signed in as Ama");
        }

        @Test
        void offlineShowsTheCachedLinesMarkedAndNothingElse() throws Exception {   // D1, UI-5
            home(true, List.of(new NetLine(USD, 3_000)));

            String page = render("home");

            assertThat(page).containsSubsequence("Offline — showing last known state", "You're owed $30.00");
            assertThat(elementWith(page, "offline", "Offline — showing last known state")).contains("offline");
            assertThat(page).containsSubsequence(
                    "Waiting for your approval", "Can't be loaded right now",
                    "Sent by you, waiting", "Can't be loaded right now",
                    "Active loans", "Can't be loaded right now");
            assertThat(page).doesNotContain("Signed in as", "No active loans", "Nothing is waiting for you");
        }

        @Test
        void offlineWithNothingCachedIsNeverAllSquare() throws Exception {         // D2
            home(true, null);

            String page = render("home");

            assertThat(page).contains("Offline — showing last known state")
                    .doesNotContain("all square", "You're owed", "You owe");
        }

        @Test
        void offlineWithAnEmptyCacheIsAllSquareMarkedOffline() throws Exception {  // D1b, decided 2026-12-01
            home(true, List.of());

            assertThat(render("home")).containsSubsequence(
                    "Offline — showing last known state", "You're all square: nothing approved yet.");
        }

        @Test
        void emptySectionsStayOnScreenMuted() throws Exception {                   // decided 2026-11-22
            home(false, List.of(new NetLine(USD, 3_000)));

            assertThat(render("home")).contains("Nothing is waiting for you.", "Nothing you sent is waiting.",
                    "No active loans.");
        }
    }

    // ---- Home: the active loans (7.2) ------------------------------------------------------

    @Nested
    class HomeLoans {

        private HomeLoan loan(boolean viewerIsLender, String other, long amount, LoanAction action, UUID id) {
            return new HomeLoan(new ActiveLoan(id, USD, amount, LocalDate.of(2026, 10, 3), viewerIsLender,
                    UUID.randomUUID(), other, true, false, amount, 0), action);
        }

        @Test
        void eachLoanReadsFromTheViewersSideWithWhatItOffersInPlaceOfRepay() throws Exception {   // L4-L7
            UUID owedToBen = UUID.randomUUID();
            Harness.model.putAll(Map.of("offline", false, "netLines", List.of(), "loans", List.of(
                    loan(true, "Ben", 5_000, LoanAction.NONE, UUID.randomUUID()),
                    loan(false, "Frank", 1_000, LoanAction.LENDER_DEACTIVATED, UUID.randomUUID()),
                    loan(false, "Dan", 1_500, LoanAction.REPAYMENT_WAITING, UUID.randomUUID()),
                    loan(false, "Ben", 2_000, LoanAction.REPAY, owedToBen))));

            String page = render("home");

            assertThat(page).containsSubsequence(
                    "You lent Ben $50.00", "Oct 3, 2026",
                    "You borrowed $10.00 from Frank",
                    "Frank's account is deactivated, so this loan can't be repaid in the app.",
                    "You borrowed $15.00 from Dan", "Repayment waiting for Dan",
                    "You borrowed $20.00 from Ben", "/repayments/new?loan=" + owedToBen, "Repay");
            assertThat(page.split("/repayments/new\\?loan=", -1)).as("one Repay link, L7 only").hasSize(2);
            assertThat(page).as("nothing paid, nothing waiting: no extra words").doesNotContain("still owed", "waiting for Ben");
        }

        @Test
        void aLoanPaidInPartShowsWhatIsStillOwedAndWhatIsWaiting() throws Exception {   // SRS 1.20, CR-25
            UUID loanId = UUID.randomUUID();
            HomeLoan partly = new HomeLoan(new ActiveLoan(loanId, USD, 10_000, LocalDate.of(2026, 10, 3), false,
                    UUID.randomUUID(), "Ama", true, false, 7_000, 3_000), LoanAction.REPAY);
            Harness.model.putAll(Map.of("offline", false, "netLines", List.of(), "loans", List.of(partly)));

            String page = render("home");

            assertThat(page).containsSubsequence(
                    "You borrowed $100.00 from Ama", "Oct 3, 2026", "$70.00 still owed",
                    "/repayments/new?loan=" + loanId, "Repay", "$30.00 waiting for Ama");
            assertThat(elementWith(page, "muted", "$30.00 waiting for Ama")).contains("muted");
        }
    }

    // ---- People (7.3, Example 2) -----------------------------------------------------------

    @Nested
    class People {

        @Test
        void example2() throws Exception {                                         // P2, P4-P6, USE-3
            Harness.model.put("lines", List.of(
                    new PersonLine(DAN, "Dan", true, EUR, -1_500),
                    new PersonLine(BEN, "Ben", true, USD, 3_000),
                    new PersonLine(EVE, "Eve", true, USD, 0),
                    new PersonLine(CHLOE, "Chloé", true, XAF, 10_000),
                    new PersonLine(FRANK, "Frank", false, XAF, 5_000)));

            String page = render("people");

            assertThat(page).containsSubsequence(
                    "Euros (EUR)", "You owe Dan €15.00",
                    "US dollars (USD)", "Ben owes you $30.00", "You and Eve are even",
                    "CFA francs (XAF)", "Chloé owes you FCFA10,000", "Frank owes you FCFA5,000", "· deactivated");
            assertThat(page).contains("/people/" + DAN, "/people/" + BEN, "/people/" + EVE, "/people/" + FRANK);
            assertThat(elementWith(page, "muted", "You and Eve are even")).contains("muted");
            assertThat(elementWith(page, "person-line", "Ben owes you")).doesNotContain("muted");
            assertThat(page.split(java.util.regex.Pattern.quote(">US dollars (USD)<"), -1)).as("one heading per currency").hasSize(2);
        }

        @Test
        void nobodyYet() throws Exception {
            Harness.model.put("lines", List.of());

            assertThat(render("people")).contains("No balances with anyone yet.");
        }
    }

    // ---- The person screen (Examples 3 to 5, A6) -------------------------------------------

    @Nested
    class Person {

        private PersonRecord record(HistoryDirection direction, long amount, int day,
                                    HistoryDirection targetDirection, LocalDate targetDate) {
            return record(USD, direction, amount, day, targetDirection, targetDate);
        }

        private PersonRecord record(Currency currency, HistoryDirection direction, long amount, int day,
                                    HistoryDirection targetDirection, LocalDate targetDate) {
            LedgerTransaction t = new LedgerTransaction(UUID.randomUUID(), TransactionKind.LOAN, AMA.memberId(), BEN,
                    amount, currency, LocalDate.of(2026, 10, day), null, TransactionStatus.APPROVED, null, AMA.memberId(),
                    Instant.now(), Instant.now(), null, null, UUID.randomUUID());
            return new PersonRecord(t, direction, targetDirection, targetDate);
        }

        @Test
        void example3TheBalanceThenEveryRecordAndTheCorrectionUnderWhatItUndoes() throws Exception {   // T-Cpty-2a
            Harness.model.put("screen", new PersonScreen(BEN, "Ben", true, false, List.of(
                    new CurrencyGroup(USD, 3_000, List.of(
                            record(YOU_LENT, 1_200, 1, null, null),
                            record(CORRECTION, 1_200, 4, YOU_LENT, LocalDate.of(2026, 10, 1)),
                            record(YOU_LENT, 5_000, 3, null, null),
                            record(YOU_BORROWED, 2_000, 10, null, null))))));

            String page = render("person");

            assertThat(page).containsSubsequence(
                    "Ben owes you $30.00",
                    "You lent Ben $12.00", "Oct 1, 2026",
                    "Correction: undoes “You lent Ben $12.00” from Oct 1, 2026", "Oct 4, 2026",
                    "You lent Ben $50.00", "Oct 3, 2026",
                    "You borrowed $20.00 from Ben", "Oct 10, 2026",
                    "Full history with Ben");
            assertThat(page).contains("/history?with=" + BEN).doesNotContain("deactivated");
        }

        @Test
        void example4EvenIsWordedAsOnPeopleAndMuted() throws Exception {           // A5, Dashboard.Counterparty-3
            Harness.model.put("screen", new PersonScreen(EVE, "Eve", true, false, List.of(
                    new CurrencyGroup(USD, 0, List.of(
                            record(YOU_BORROWED, 2_500, 2, null, null),
                            record(YOU_REPAID, 2_500, 15, null, null))))));

            String page = render("person");

            assertThat(page).containsSubsequence("You and Eve are even", "You borrowed $25.00 from Eve",
                    "You paid Eve back $25.00");
            assertThat(elementWith(page, "muted", "You and Eve are even")).contains("muted");
        }

        @Test
        void example5ADeactivatedMemberWithSomethingLeftSaysItCannotBeSettled() throws Exception {   // A4
            Harness.model.put("screen", new PersonScreen(FRANK, "Frank", false, true, List.of(
                    new CurrencyGroup(XAF, 5_000, List.of(record(XAF, YOU_LENT, 5_000, 5, null, null))))));

            assertThat(render("person")).containsSubsequence(
                    "Frank owes you FCFA5,000", "· deactivated",
                    "Frank's account is deactivated, so this balance can't be repaid or undone in the app.",
                    "Full history with Frank");
        }

        @Test
        void aDeactivatedMemberAtZeroIsEvenWithNothingToSettle() throws Exception {   // A6
            Harness.model.put("screen", new PersonScreen(FRANK, "Frank", false, false, List.of(
                    new CurrencyGroup(XAF, 0, List.of(record(XAF, YOU_LENT, 5_000, 5, null, null))))));

            assertThat(render("person")).containsSubsequence("You and Frank are even", "· deactivated")
                    .doesNotContain("can't be repaid or undone");
        }

        @Test
        void oneSectionPerCurrency() throws Exception {                            // decided 2026-12-01
            Harness.model.put("screen", new PersonScreen(BEN, "Ben", true, false, List.of(
                    new CurrencyGroup(USD, 3_000, List.of(record(YOU_LENT, 3_000, 3, null, null))),
                    new CurrencyGroup(XAF, -2_000, List.of(record(XAF, YOU_BORROWED, 2_000, 1, null, null))))));

            assertThat(render("person")).containsSubsequence(
                    "Ben owes you $30.00", "You lent Ben $30.00",
                    "You owe Ben FCFA2,000", "You borrowed FCFA2,000 from Ben");
        }
    }

    // ---- The offline page (D3; AVL-2, AVL-3) ----------------------------------------------

    @Nested
    class Offline {

        @Test
        void aScreenThatCouldNotBeReadSaysSoAndLeadsHome() throws Exception {      // D3
            Harness.model.put("nothingSaved", false);

            String page = render("offline");

            assertThat(page).contains("The ledger can't be reached right now. Try again in a few minutes.", "Back to Home")
                    .doesNotContain("Nothing was saved");
            assertThat(elementWith(page, "offline", "The ledger can't be reached")).contains("offline");
        }

        @Test
        void aFormThatCouldNotBeSavedSaysNothingWasSaved() throws Exception {     // AVL-3, T-Net-5b
            Harness.model.put("nothingSaved", true);

            assertThat(render("offline")).contains("Nothing was saved. Send it again once the app is back.");
        }
    }
}
