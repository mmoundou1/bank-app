package com.moundou.bank.web;

import com.moundou.bank.NotPermittedException;
import com.moundou.bank.i18n.Formats;
import com.moundou.bank.identity.GoogleSignIn;
import com.moundou.bank.identity.SignedInMember;
import com.moundou.bank.ledger.ActiveLoan;
import com.moundou.bank.ledger.DashboardService;
import com.moundou.bank.ledger.DashboardService.Home;
import com.moundou.bank.ledger.DashboardService.HomeLoan;
import com.moundou.bank.ledger.DashboardService.Net;
import com.moundou.bank.ledger.DashboardService.PersonLine;
import com.moundou.bank.ledger.DashboardService.PersonScreen;
import com.moundou.bank.ledger.DualConfirmationService.TransactionQueue;
import com.moundou.bank.ledger.LoanAction;
import com.moundou.bank.ledger.NetLine;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;

import java.time.LocalDate;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

/**
 * Fast suite, no database. GET /, GET /people and GET /people/{id} (MB-15, MB-17): who
 * reaches them, that DashboardController asks DashboardService for the signed-in member's
 * own screens, and the model it hands each template (the model each template's comment
 * lists). The rules are DashboardService's, tested on real rows in DashboardServiceIT.
 *
 * The offline page comes from OfflineHandler, a @ControllerAdvice that @WebMvcTest picks
 * up by itself: any DataAccessException or TransactionException becomes the offline page,
 * status 503 (Dashboard 7.6, D3). EntryWebTests checks it on a form (T-Net-5b).
 */
@WebMvcTest(DashboardController.class)
@Import({SecurityConfig.class, Formats.class})
class DashboardWebTests {

    static final SignedInMember AMA = RolesAndProfileWebTests.MEMBER;
    static final Currency USD = Currency.getInstance("USD");
    static final UUID BEN = UUID.randomUUID();

    @Autowired MockMvc mvc;
    @MockBean GoogleSignIn googleSignIn;
    @MockBean DashboardService dashboard;

    final TransactionQueue queue = new TransactionQueue(List.of(), List.of(), Map.of());
    final List<NetLine> lines = List.of(new NetLine(USD, 3_000));
    final List<HomeLoan> loans = List.of(new HomeLoan(new ActiveLoan(UUID.randomUUID(), USD, 5_000,
            LocalDate.of(2026, 10, 3), true, BEN, "Ben", true, false, 5_000, 0), LoanAction.NONE));

    // ---- who reaches the screens ---------------------------------------------------------

    @Test
    void nobodySignedInIsSentToSignIn() throws Exception {                         // W1, Auth.Login-2
        for (String path : List.of("/", "/people", "/people/" + BEN)) {
            mvc.perform(get(path)).andExpect(redirectedUrlPattern("**/login"));
        }
        verifyNoInteractions(dashboard);
    }

    // ---- Home ----------------------------------------------------------------------------

    @Test
    void homeIsTheSignedInMembersOwnLiveHome() throws Exception {                  // W2
        when(dashboard.home(AMA.memberId())).thenReturn(new Home(new Net.Live(lines), Optional.of("Ama"),
                Optional.of(queue), Optional.of(loans)));

        mvc.perform(get("/").with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isOk())
                .andExpect(view().name("home"))
                .andExpect(model().attribute("displayName", "Ama"))
                .andExpect(model().attribute("offline", false))
                .andExpect(model().attribute("netLines", lines))
                .andExpect(model().attribute("toDecide", queue.toDecide()))
                .andExpect(model().attribute("waiting", queue.waiting()))
                .andExpect(model().attribute("names", queue.names()))
                .andExpect(model().attribute("loans", loans))
                .andExpect(content().string(containsString("Signed in as Ama")));
        verify(dashboard).home(AMA.memberId());
    }

    @Test
    void homeWithTheDatabaseDownStillShowsHomeNotTheOfflinePage() throws Exception {   // W3, D1
        when(dashboard.home(AMA.memberId())).thenReturn(new Home(new Net.Cached(lines), Optional.empty(),
                Optional.empty(), Optional.empty()));

        mvc.perform(get("/").with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isOk())
                .andExpect(view().name("home"))
                .andExpect(model().attribute("offline", true))
                .andExpect(model().attribute("netLines", lines))
                .andExpect(model().attribute("displayName", nullValue()))
                .andExpect(model().attribute("toDecide", nullValue()))
                .andExpect(model().attribute("loans", nullValue()))
                .andExpect(content().string(containsString("Offline — showing last known state")))
                .andExpect(content().string(not(containsString("Signed in as"))));
    }

    @Test
    void homeAfterARestartWithTheDatabaseDownHasNoLines() throws Exception {      // D2
        when(dashboard.home(AMA.memberId())).thenReturn(new Home(new Net.Unavailable(), Optional.empty(),
                Optional.empty(), Optional.empty()));

        mvc.perform(get("/").with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("offline", true))
                .andExpect(model().attribute("netLines", nullValue()));
    }

    // ---- People --------------------------------------------------------------------------

    @Test
    void peopleAreTheSignedInMembersOwnLines() throws Exception {                 // W4
        List<PersonLine> people = List.of(new PersonLine(BEN, "Ben", true, USD, 3_000));
        when(dashboard.people(AMA.memberId())).thenReturn(people);

        mvc.perform(get("/people").with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isOk())
                .andExpect(view().name("people"))
                .andExpect(model().attribute("lines", people))
                .andExpect(content().string(containsString("Ben owes you $30.00")));
    }

    // ---- A person's screen ---------------------------------------------------------------

    @Test
    void aPersonsScreenIsAskedForWithTheSignedInMemberAndThatId() throws Exception {   // W5
        PersonScreen screen = new PersonScreen(BEN, "Ben", true, false, List.of());
        when(dashboard.person(AMA.memberId(), BEN)).thenReturn(screen);

        mvc.perform(get("/people/" + BEN).with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isOk())
                .andExpect(view().name("person"))
                .andExpect(model().attribute("screen", screen));
        verify(dashboard).person(AMA.memberId(), BEN);
    }

    @Test
    void someoneTheMemberSharesNoApprovedRecordWithIsForbidden() throws Exception {   // W6, A1-A3
        when(dashboard.person(AMA.memberId(), BEN)).thenThrow(new NotPermittedException(AMA.memberId(), "open"));

        mvc.perform(get("/people/" + BEN).with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isForbidden());
    }

    @Test
    void somethingThatIsNotAnIdIsABadRequestAndNeverReachesTheService() throws Exception {   // W7, decided 2026-12-03
        mvc.perform(get("/people/not-an-id").with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isBadRequest());
        verify(dashboard, never()).person(any(), any());
    }

    // ---- The database is down: the offline page (D3) --------------------------------------

    @Test
    void peopleWithTheDatabaseDownIsTheOfflinePage() throws Exception {           // W8, D3
        when(dashboard.people(AMA.memberId())).thenThrow(new CannotGetJdbcConnectionException("db.internal:5432 refused"));

        mvc.perform(get("/people").with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(view().name("offline"))
                .andExpect(model().attribute("nothingSaved", false))
                .andExpect(content().string(containsString("be reached right now. Try again in a few minutes.")))
                .andExpect(content().string(not(containsString("Nothing was saved"))));
    }

    @Test
    void aSnapshotThatCannotOpenIsTheOfflinePageToo() throws Exception {          // W9, D3
        when(dashboard.person(AMA.memberId(), BEN)).thenThrow(new CannotCreateTransactionException("db.internal:5432 refused"));

        mvc.perform(get("/people/" + BEN).with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(view().name("offline"));
    }

    @Test
    void theOfflinePageNeverShowsTheErrorItself() throws Exception {              // W10, SEC-5
        when(dashboard.people(AMA.memberId())).thenThrow(new CannotGetJdbcConnectionException("db.internal:5432 refused"));

        mvc.perform(get("/people").with(oidcLogin().oidcUser(AMA)))
                .andExpect(content().string(not(containsString("db.internal"))))
                .andExpect(content().string(not(containsString("Exception"))));
    }
}