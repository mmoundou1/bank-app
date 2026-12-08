package com.moundou.bank.web;

import com.moundou.bank.i18n.Formats;
import com.moundou.bank.identity.GoogleSignIn;
import com.moundou.bank.identity.Member;
import com.moundou.bank.identity.MemberDirectory;
import com.moundou.bank.identity.SignedInMember;
import com.moundou.bank.ledger.Amounts;
import com.moundou.bank.ledger.EntryRequest;
import com.moundou.bank.ledger.EntryService;
import com.moundou.bank.ledger.EntryService.SplitPreview;
import com.moundou.bank.ledger.EntryValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Fast suite, no database. The split preview's web side (MB-11, UI-7): the route, who
 * may call it, that it always asks as the signed-in member, and how each of the
 * service's three answers is worded in the line under the amount. Which answer applies
 * is the service's business and is tested in SplitPreviewIT; here the service is a
 * stand-in.
 *
 * <p>The answer is not a page but one element, {@code <p id="split-preview">}, which
 * htmx puts in place of the empty one on the entry form.
 */
@WebMvcTest(EntryController.class)
@Import({SecurityConfig.class, Formats.class})
class SplitPreviewWebTests {

    static final SignedInMember AMA = RolesAndProfileWebTests.MEMBER;
    static final UUID BEN = UUID.randomUUID();
    static final UUID KEY = UUID.randomUUID();

    @Autowired MockMvc mvc;
    @MockBean GoogleSignIn googleSignIn;
    @MockBean EntryService entries;
    @MockBean EntryValidator validator;
    @MockBean MemberDirectory members;

    @BeforeEach
    void family() {
        when(members.findById(AMA.memberId())).thenReturn(Optional.of(
                new Member(AMA.memberId(), "Ama", ZoneId.of("Africa/Douala"), true)));
        when(members.counterpartiesFor(AMA.memberId())).thenReturn(List.of(
                new Member(BEN, "Ben", ZoneId.of("Africa/Douala"), true)));
        when(validator.today(any())).thenReturn(LocalDate.of(2026, 12, 6));
        when(entries.submissionKey()).thenReturn(KEY);
    }

    /** What htmx sends: the whole form, as the browser would submit it, but as a GET. */
    static MockHttpServletRequestBuilder askWhileTyping(String amount) {
        return get("/transactions/new/split-preview")
                .param("submissionKey", KEY.toString())
                .param("openingBalance", "false")
                .param("counterpartyId", BEN.toString())
                .param("split", "true")
                .param("_split", "on")
                .param("amountText", amount)
                .param("currencyCode", "USD")
                .param("date", "2026-12-06")
                .param("note", "")
                .with(oidcLogin().oidcUser(AMA));
    }

    void serviceAnswers(SplitPreview answer) {
        when(entries.splitPreview(eq(AMA.memberId()), any(EntryRequest.class), any(Locale.class))).thenReturn(answer);
    }

    // ---- who may ask -------------------------------------------------------------------

    @Test
    void nobodySignedInIsSentToSignIn() throws Exception {   // Auth.Login-2
        mvc.perform(get("/transactions/new/split-preview").param("split", "true"))
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    void itAsksAsTheSignedInMember_withTheFormAsTyped() throws Exception {
        serviceAnswers(new SplitPreview.Hidden());

        mvc.perform(askWhileTyping("25.01")).andExpect(status().isOk());

        // The viewer comes from the session, never from the form; the four fields the
        // preview reads arrive as the form had them.
        ArgumentCaptor<EntryRequest> typed = ArgumentCaptor.forClass(EntryRequest.class);
        verify(entries).splitPreview(eq(AMA.memberId()), typed.capture(), any(Locale.class));
        assertThat(typed.getValue().split()).isTrue();
        assertThat(typed.getValue().counterpartyId()).isEqualTo(BEN);
        assertThat(typed.getValue().amountText()).isEqualTo("25.01");
        assertThat(typed.getValue().currencyCode()).isEqualTo("USD");
    }

    // ---- the three answers, worded -------------------------------------------------------

    @Test
    void aHalf_isWorded_withTheNameAndTheAmountInItsCurrency() throws Exception {   // T-Entry-11c
        serviceAnswers(new SplitPreview.Half("Ben", 1251, Currency.getInstance("USD")));

        mvc.perform(askWhileTyping("25.01"))
                .andExpect(content().string(allOf(
                        containsString("id=\"split-preview\""),
                        containsString("Ben&#39;s half: $12.51"))));   // the apostrophe arrives escaped
    }

    @Test
    void aHalfInFrancs_hasNoDecimals() throws Exception {   // I18N-3, ADR-013
        serviceAnswers(new SplitPreview.Half("Ben", 1251, Currency.getInstance("XAF")));

        mvc.perform(askWhileTyping("2501"))
                .andExpect(content().string(allOf(
                        containsString("Ben&#39;s half: "),
                        containsString("1,251"),
                        not(containsString("1,251.00")))));
    }

    @Test
    void anError_isTheSameMessageSaveWouldShow() throws Exception {
        serviceAnswers(new SplitPreview.Error(Amounts.TOO_PRECISE));

        mvc.perform(askWhileTyping("12.345"))
                .andExpect(content().string(allOf(
                        containsString("id=\"split-preview\""),
                        containsString("class=\"error\""),
                        containsString("That amount is finer than this currency allows"))));
    }

    @Test
    void noLine_isAnEmptyPlaceholder_soTheNextAnswerCanReplaceIt() throws Exception {
        serviceAnswers(new SplitPreview.Hidden());

        String body = mvc.perform(askWhileTyping(""))
                .andExpect(content().string(containsString("id=\"split-preview\"")))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("half").doesNotContain("class=\"error\"");
    }

    @Test
    void theAnswerIsOneLine_notAWholePage() throws Exception {
        serviceAnswers(new SplitPreview.Half("Ben", 2000, Currency.getInstance("USD")));

        mvc.perform(askWhileTyping("40.00"))
                .andExpect(content().string(allOf(
                        matchesPattern("(?s)\\s*<p id=\"split-preview\".*</p>\\s*"),
                        not(containsString("<html")),
                        not(containsString("<form")))));
    }

    // ---- the entry form asks for it ------------------------------------------------------

    @Test
    void theEntryForm_hasThePlaceholder_andAsksTheServerWhileTheMemberTypes() throws Exception {
        mvc.perform(get("/transactions/new").with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isOk())
                .andExpect(content().string(allOf(
                        containsString("hx-get=\"/transactions/new/split-preview\""),
                        containsString("hx-target=\"#split-preview\""),
                        containsString("<p id=\"split-preview\""),
                        containsString("/webjars/htmx.org/"))));
    }

    @Test
    void theHtmxTheFormLoads_isReallyServed() throws Exception {   // the template's version matches pom.xml
        String page = mvc.perform(get("/transactions/new").with(oidcLogin().oidcUser(AMA)))
                .andReturn().getResponse().getContentAsString();
        var src = java.util.regex.Pattern.compile("src=\"(/webjars/htmx\\.org/[^\"]+)\"").matcher(page);
        assertThat(src.find()).as("the form loads htmx").isTrue();

        mvc.perform(get(src.group(1)).with(oidcLogin().oidcUser(AMA)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("htmx")));
    }
}