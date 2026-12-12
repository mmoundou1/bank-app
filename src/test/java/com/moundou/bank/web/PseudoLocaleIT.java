package com.moundou.bank.web;

import com.moundou.bank.identity.Role;
import com.moundou.bank.identity.SignedInMember;
import com.moundou.bank.notification.EmailGateway;
import com.moundou.bank.notification.EmailMessage;
import com.moundou.bank.notification.OutboxWorker;
import com.moundou.bank.support.LedgerFixtures;
import com.moundou.bank.support.TestDatabase;
import jakarta.servlet.RequestDispatcher;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.MessageSource;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.moundou.bank.support.LedgerFixtures.EUR;
import static com.moundou.bank.support.LedgerFixtures.USD;
import static com.moundou.bank.support.LedgerFixtures.XAF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Slow suite. T-I18N-1a, the pseudo-locale half (I18N-1, ADR-014; the build-check half is
 * TemplateTextTests).
 *
 * The whole application runs on real Postgres with one change: its messages come from a
 * pseudo-locale that wraps every message in markers, so "Save" reads ⟦Save⟧. The change is
 * made from the test harness, by replacing the messageSource bean; nothing in the
 * production code knows about it (CON-7). The test then visits every screen, sends every
 * form both wrong and right (so each validation message and each confirmation shows),
 * opens the error page, and lets the outbox worker compose the three alert emails.
 *
 * What a member reads must then be either marked or data. Data is what the members typed
 * or what the app formats rather than words: names, email addresses, notes, amounts,
 * dates, time-zone names. Anything else with a letter in it is a literal in a template or
 * in Java and fails, with the page and the words named.
 *
 * A message whose key is missing shows as ??key_en??, unmarked, so it fails here too.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PseudoLocaleIT {

    static final String OPEN = "⟦";
    static final String CLOSE = "⟧";

    static final UUID AMA = UUID.randomUUID();
    static final SignedInMember AMA_SIGNED_IN =
            RolesAndProfileWebTests.signedIn(AMA, "Ama", Role.FAMILY_ADMINISTRATOR);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.migrateFromEmpty();
        registry.add("spring.datasource.url", TestDatabase::jdbcUrl);
        registry.add("spring.datasource.username", TestDatabase::username);
        registry.add("spring.datasource.password", TestDatabase::password);
        registry.add("bank.notification.base-url", () -> "https://bank.example");    // links in the emails
    }

    @TestConfiguration
    static class PseudoLocale {

        /** Named messageSource, so Spring Boot's own (MessageSourceAutoConfiguration) steps aside. */
        @Bean
        MessageSource messageSource() {
            ResourceBundleMessageSource english = new ResourceBundleMessageSource();
            english.setBasename("messages");                      // as application.yml
            english.setDefaultEncoding("UTF-8");
            english.setFallbackToSystemLocale(false);
            return new Marked(english);
        }

        /** Keeps every email the worker composes, instead of sending it to Brevo. */
        @Bean
        @Primary
        CapturingGateway capturingGateway() {
            return new CapturingGateway();
        }
    }

    /** Every message, wrapped in markers. Arguments that are themselves messages get their own. */
    record Marked(MessageSource english) implements MessageSource {

        @Override
        public String getMessage(String code, Object[] args, String defaultMessage, Locale locale) {
            String message = english.getMessage(code, args, defaultMessage, locale);
            return message == null ? null : OPEN + message + CLOSE;
        }

        @Override
        public String getMessage(String code, Object[] args, Locale locale) {
            return OPEN + english.getMessage(code, args, locale) + CLOSE;
        }

        @Override
        public String getMessage(MessageSourceResolvable resolvable, Locale locale) {
            return OPEN + english.getMessage(resolvable, locale) + CLOSE;
        }
    }

    static class CapturingGateway implements EmailGateway {
        final List<EmailMessage> sent = new CopyOnWriteArrayList<>();

        @Override
        public void send(EmailMessage message) {
            sent.add(message);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired OutboxWorker worker;
    @Autowired CapturingGateway gateway;

    /** Each entry: where it was seen, and the unmarked words. Reported together at the end. */
    final List<String> problems = new ArrayList<>();
    int pagesChecked;

    @Test
    void everyWordAMemberReadsComesFromTheMessages() throws Exception {
        JdbcClient jdbc = JdbcClient.create(TestDatabase.dataSource());
        jdbc.sql("TRUNCATE notification, transaction_status_history, transaction, allowed_email, member, spring_session CASCADE").update();
        jdbc.sql("""
                INSERT INTO member (member_id, idp_subject, email, display_name, time_zone, role)
                VALUES (:id, :subject, 'ama@example.com', 'Ama', 'Africa/Douala', 'family_administrator')
                """).param("id", AMA).param("subject", "sub-" + AMA).update();
        jdbc.sql("INSERT INTO allowed_email (email) VALUES ('ama@example.com')").update();

        // A family with a record in every state, so every kind of line has something to show.
        LedgerFixtures ledger = new LedgerFixtures(jdbc);
        UUID ben = ledger.member("Ben");
        UUID chloe = ledger.member("Chloe");
        UUID dora = ledger.member("Dora");
        jdbc.sql("INSERT INTO allowed_email (email) SELECT email FROM member WHERE member_id = :id").param("id", ben).update();

        UUID lentToBen = ledger.approvedLoan(AMA, ben, 3_000, USD);                 // Outstanding: can be undone
        UUID borrowedFromBen = ledger.approvedLoan(ben, AMA, 2_000, USD);           // Ama can repay it
        UUID settled = ledger.approvedLoan(AMA, ben, 1_500, USD);
        ledger.approve(ledger.repayment(settled));                                  // undo blocked (History-11)
        ledger.approve(ledger.correction(ledger.approvedLoan(AMA, ben, 700, EUR))); // a correction card
        ledger.decline(ledger.loan(ben, AMA, 900, USD));                            // declined, with a reason
        ledger.cancel(ledger.loan(AMA, ben, 400, USD));                             // cancelled
        UUID toApprove = ledger.loan(ben, AMA, 1_000, USD);                         // waiting for Ama
        UUID toDecline = ledger.loan(ben, AMA, 1_100, USD);                         // waiting for Ama
        UUID sentByAma = ledger.loan(AMA, ben, 500, USD);                           // waiting for Ben
        ledger.approvedLoan(AMA, chloe, 5_000, XAF);                                // then Chloe leaves
        jdbc.sql("UPDATE member SET status = 'deactivated' WHERE member_id = :id").param("id", chloe).update();
        jdbc.sql("UPDATE member SET status = 'deactivated' WHERE member_id = :id").param("id", dora).update();

        // ---- every screen, as it first opens ----------------------------------------
        check("GET /login (signed out)", mvc.perform(get("/login")).andReturn());
        page("/");
        page("/people");
        page("/people/" + ben);
        page("/people/" + chloe);
        page("/history");
        page("/history?with=" + ben);
        page("/history/" + lentToBen + "/undo");
        page("/history/" + settled + "/undo");
        page("/pending/" + toApprove);
        page("/pending/" + sentByAma);
        page("/transactions/new");
        page("/transactions/new/split-preview?counterpartyId=" + ben + "&role=LENDER&split=true&amountText=25.01&currencyCode=USD");
        page("/repayments/new");
        page("/repayments/new?loan=" + borrowedFromBen);
        page("/profile");
        page("/admin");
        page("/admin/audit");
        page("/admin/audit?a=" + ben + "&b=" + chloe);

        // ---- the error page a browser is sent to (MockMvc does not follow it itself) --
        for (int status : new int[] {403, 404, 500}) {
            check("GET /error (" + status + ")", mvc.perform(get("/error").accept(MediaType.TEXT_HTML)
                            .requestAttr(RequestDispatcher.ERROR_STATUS_CODE, status)
                            .requestAttr(RequestDispatcher.ERROR_REQUEST_URI, "/pending/" + UUID.randomUUID())
                            .with(oidcLogin().oidcUser(AMA_SIGNED_IN)))
                    .andReturn());
        }

        // ---- every form, wrong first (validation messages), then right (confirmations)
        send("entry, every field wrong", post("/transactions")
                .param("submissionKey", UUID.randomUUID().toString())
                .param("counterpartyId", AMA.toString())
                .param("role", "LENDER").param("_split", "on")
                .param("amountText", "0").param("currencyCode", "XAF")
                .param("date", "2999-01-01").param("note", "taxi"));
        send("entry, too fine for the currency", post("/transactions")
                .param("submissionKey", UUID.randomUUID().toString())
                .param("counterpartyId", ben.toString())
                .param("role", "BORROWER").param("_split", "on")
                .param("amountText", "12.345").param("currencyCode", "USD")
                .param("date", "2026-09-01").param("note", "taxi"));
        String entryKey = UUID.randomUUID().toString();
        for (String attempt : List.of("entry, recorded", "entry, sent again (already recorded)")) {
            send(attempt, post("/transactions")
                    .param("submissionKey", entryKey)
                    .param("counterpartyId", ben.toString())
                    .param("role", "LENDER").param("split", "true").param("_split", "on")
                    .param("amountText", "25.01").param("currencyCode", "USD")
                    .param("date", "2026-09-01").param("note", "taxi"));
        }

        send("repayment, wrong amount", post("/repayments")
                .param("submissionKey", UUID.randomUUID().toString())
                .param("loanId", borrowedFromBen.toString())
                .param("amountText", "5.00").param("currencyCode", "USD"));
        send("repayment, a loan that can't be repaid", post("/repayments")
                .param("submissionKey", UUID.randomUUID().toString())
                .param("loanId", settled.toString())
                .param("amountText", "15.00").param("currencyCode", "USD"));
        send("repayment, recorded", post("/repayments")
                .param("submissionKey", UUID.randomUUID().toString())
                .param("loanId", borrowedFromBen.toString())
                .param("amountText", "20.00").param("currencyCode", "USD"));

        send("undo, blocked by a repayment", post("/history/" + settled + "/undo")
                .param("submissionKey", UUID.randomUUID().toString()));
        send("undo, recorded", post("/history/" + lentToBen + "/undo")
                .param("submissionKey", UUID.randomUUID().toString()).param("note", "typo"));

        send("approve", post("/pending/" + toApprove + "/approve"));
        send("approve again (no longer pending)", post("/pending/" + toApprove + "/approve"));
        send("decline with a reason", post("/pending/" + toDecline + "/decline").param("reason", "not mine"));
        send("cancel", post("/transactions/" + sentByAma + "/cancel"));
        send("cancel again (no longer pending)", post("/transactions/" + sentByAma + "/cancel"));

        send("profile, unknown zone and empty name", post("/profile")
                .param("displayName", "").param("timeZone", "Mars/Olympus"));
        send("profile, saved", post("/profile")
                .param("displayName", "Ama").param("timeZone", "Africa/Douala"));

        send("allow-list, not an address", post("/admin/allow-list").param("email", "not-an-address"));
        send("allow-list, added", post("/admin/allow-list").param("email", "eve@example.com"));
        send("allow-list, already there", post("/admin/allow-list").param("email", "eve@example.com"));
        send("allow-list, removed", post("/admin/allow-list/remove").param("email", "eve@example.com"));
        send("allow-list, the last administrator removing themselves",
                post("/admin/allow-list/remove").param("email", "ama@example.com"));
        send("deactivate, the last administrator", post("/admin/members/" + AMA + "/deactivate").param("name", "Ama"));
        send("deactivate", post("/admin/members/" + ben + "/deactivate").param("name", "Ben"));
        send("reactivate, can sign in", post("/admin/members/" + ben + "/reactivate").param("name", "Ben"));
        send("reactivate, not on the allow-list", post("/admin/members/" + dora + "/reactivate").param("name", "Dora"));
        page("/admin");                                                             // after every change

        // ---- the alert emails ----------------------------------------------------------
        // The forms above queued a pending alert (entry, repayment, undo), settlement alerts
        // (approve, decline) and a cancellation alert. The worker composes each one.
        worker.runOnce();
        Set<String> subjects = new LinkedHashSet<>();
        for (EmailMessage email : gateway.sent) {
            subjects.add(email.subject());
            checkText("email subject: " + email.subject(), email.subject());
            checkHtml("email body: " + email.subject(), email.body());
        }

        assertThat(problems).as("text that is neither marked nor data").isEmpty();
        assertThat(subjects).as("one subject per kind of alert, at least").hasSizeGreaterThanOrEqualTo(3);
        assertThat(pagesChecked).as("pages and emails checked").isGreaterThan(40);
    }

    // ---- visiting -----------------------------------------------------------------------

    private void page(String url) throws Exception {
        check("GET " + url, mvc.perform(get(url).with(oidcLogin().oidcUser(AMA_SIGNED_IN))).andReturn());
    }

    /** Sends the form, checks what comes back, and if it is a redirect, the page it leads to with its flash message. */
    private void send(String what, MockHttpServletRequestBuilder form) throws Exception {
        MvcResult result = mvc.perform(form.with(oidcLogin().oidcUser(AMA_SIGNED_IN)).with(csrf())).andReturn();
        check(what, result);
        String target = result.getResponse().getRedirectedUrl();
        if (target != null) {
            check(what + " -> " + target, mvc.perform(get(target)
                    .flashAttrs(result.getFlashMap())
                    .with(oidcLogin().oidcUser(AMA_SIGNED_IN))).andReturn());
        }
    }

    private void check(String where, MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        if (!body.isBlank()) {
            checkHtml(where, body);
        }
    }

    // ---- checking -----------------------------------------------------------------------

    /** The attributes a member reads or hears, as TemplateTextTests lists them. */
    private static final List<String> TEXT_ATTRIBUTES = List.of("placeholder", "title", "alt", "aria-label", "label");

    private void checkHtml(String where, String html) {
        Document page = Jsoup.parse(html);
        page.select("script, style").remove();
        StringBuilder read = new StringBuilder(page.title()).append(' ').append(page.body().text());
        for (Element element : page.getAllElements()) {
            for (String attribute : TEXT_ATTRIBUTES) {
                if (element.hasAttr(attribute)) {
                    read.append(' ').append(element.attr(attribute));
                }
            }
            if (element.is("input[type=submit], input[type=button], input[type=reset]")) {
                read.append(' ').append(element.attr("value"));
            }
        }
        checkText(where, read.toString());
    }

    private void checkText(String where, String text) {
        pagesChecked++;
        String left = text;
        String before;
        do {                                                     // innermost first, for nested messages
            before = left;
            left = left.replaceAll(OPEN + "[^" + OPEN + CLOSE + "]*" + CLOSE, " ");
        } while (!left.equals(before));
        left = DATA.matcher(left).replaceAll(" ");
        List<String> words = new ArrayList<>();
        Matcher word = WORD_WITH_A_LETTER.matcher(left);
        while (word.find() && words.size() < 12) {
            if (!ZONES.contains(word.group())) {                 // the profile's time-zone list
                words.add(word.group());
            }
        }
        if (!words.isEmpty()) {
            problems.add(where + ": " + words);
        }
    }

    /**
     * Data, not words: member names, the notes and reasons typed above, email addresses,
     * dates and timestamps as Formats writes them in English (I18N-3), and currency
     * symbols. A stray marker counts as a word, so it is not listed here.
     */
    private static final Pattern DATA = Pattern.compile(String.join("|",
            "\\b(Ama|Ben|Chloe|Dora|taxi|typo|not mine)\\b",
            "[\\w.+-]+@example\\.com",
            "\\b(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) \\d{1,2}, \\d{4}(,? \\d{1,2}:\\d{2}[\\s\\u202f]?[AP]M)?",
            "FCFA"));

    private static final Pattern WORD_WITH_A_LETTER = Pattern.compile("[^\\s]*\\p{L}[^\\s]*");

    /** Time-zone ids such as Africa/Douala, which the profile lists as they are. */
    private static final Set<String> ZONES = ZoneId.getAvailableZoneIds();
}
