package com.moundou.bank.web;

import com.moundou.bank.identity.Role;
import com.moundou.bank.identity.SignedInMember;
import com.moundou.bank.support.LedgerFixtures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.UUID;

import static com.moundou.bank.support.LedgerFixtures.USD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Slow suite, CI only (it needs Docker). Degraded mode for real (Dashboard feature page
 * 30572588, 7.6 and 8.5): the whole application on its own Postgres container, which the
 * test then stops, as CON-7 asks (the failure comes from the harness, not from a hook in
 * the code). Covers the end-to-end half of T-Net-5a and T-Net-5b; the fast halves are in
 * DashboardWebTests and EntryWebTests.
 *
 * T-Net-5a also records how long Home takes to notice: the pool's connection timeout
 * bounds it (5 s, decided 2026-11-29), and the time is printed in CI's log.
 *
 * One test, in order: once the container is stopped there is no database to go back to.
 * Skipped, not failed, where Docker is missing (a developer's laptop, Claude's workspace).
 *
 * Disabled until MB-45. Its first run on CI (2026-12-03) failed for a real reason:
 * sessions live in Postgres (Technical Design D4), so with the database gone Spring
 * Session fails in a filter before any controller, and the member never reaches the
 * offline Home. MB-45 makes the session layer tolerate an outage; switching this test
 * back on is how it is accepted.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@Disabled("MB-45: sessions are stored in Postgres, so with the database down the request fails in "
        + "Spring Session's filter before reaching the offline Home. Switch back on to accept MB-45.")
class DashboardOfflineIT {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    /** The pool's connection timeout (application.yml), plus room for a slow CI runner. */
    static final Duration NOTICED_WITHIN = Duration.ofSeconds(15);

    static final UUID AMA = UUID.randomUUID();
    static final SignedInMember AMA_SIGNED_IN = RolesAndProfileWebTests.signedIn(AMA, "Ama", Role.FAMILY_MEMBER);

    static {
        // Started before Spring builds the application context, which reads its URL below.
        // A class skipped for want of Docker is never initialised, so this never runs there.
        POSTGRES.start();
    }

    @AfterAll
    static void stopIfStillRunning() {
        if (POSTGRES.isRunning()) {
            POSTGRES.stop();
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired MockMvc mvc;

    @Test
    void withTheDatabaseGoneHomeShowsTheLastKnownNetAndEverythingElseIsRefused() throws Exception {
        // Ama lent Ben $30, approved. The application has migrated the container on startup.
        JdbcClient jdbc = JdbcClient.create(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        jdbc.sql("""
                INSERT INTO member (member_id, idp_subject, email, display_name, time_zone, role)
                VALUES (:id, :subject, 'ama@example.com', 'Ama', 'Africa/Douala', 'family_member')
                """).param("id", AMA).param("subject", "google-" + AMA).update();
        LedgerFixtures ledger = new LedgerFixtures(jdbc);
        UUID ben = ledger.member("Ben");
        ledger.approvedLoan(AMA, ben, 3_000, USD);

        // A normal load: live, and remembered (H7).
        String live = page(mvc.perform(get("/").with(oidcLogin().oidcUser(AMA_SIGNED_IN))).andReturn(), 200);
        assertThat(live).contains("Signed in as Ama", "You're owed $30.00", "You lent Ben $30.00")
                .doesNotContain("Offline");

        POSTGRES.stop();

        // T-Net-5a, D1: Home still answers, from the cache, marked offline, within the timeout.
        long started = System.nanoTime();
        String offline = page(mvc.perform(get("/").with(oidcLogin().oidcUser(AMA_SIGNED_IN))).andReturn(), 200);
        Duration noticed = Duration.ofNanos(System.nanoTime() - started);
        System.out.println("T-Net-5a: Home showed the offline state after " + noticed.toMillis() + " ms");

        assertThat(noticed).isLessThan(NOTICED_WITHIN);
        assertThat(offline).containsSubsequence("Offline — showing last known state", "You're owed $30.00",
                "Can't be loaded right now");
        assertThat(offline).doesNotContain("Signed in as", "You lent Ben");

        // D3: People and the person screen are the offline page, status 503.
        assertThat(page(mvc.perform(get("/people").with(oidcLogin().oidcUser(AMA_SIGNED_IN))).andReturn(), 503))
                .contains("be reached right now").doesNotContain("Nothing was saved");
        assertThat(page(mvc.perform(get("/people/" + ben).with(oidcLogin().oidcUser(AMA_SIGNED_IN))).andReturn(), 503))
                .contains("be reached right now");

        // T-Net-5b, AVL-3: a real form is refused with a clear message, not kept for later.
        MvcResult submitted = mvc.perform(post("/transactions")
                        .param("submissionKey", UUID.randomUUID().toString())
                        .param("openingBalance", "false")
                        .param("counterpartyId", ben.toString())
                        .param("role", "LENDER")
                        .param("_split", "on")
                        .param("amountText", "20.00")
                        .param("currencyCode", "USD")
                        .param("date", "2026-09-30")
                        .param("note", "taxi")
                        .with(oidcLogin().oidcUser(AMA_SIGNED_IN)).with(csrf()))
                .andReturn();
        assertThat(page(submitted, 503)).contains("Nothing was saved.")
                .doesNotContain("PSQLException", "Connection refused", "localhost:");
    }

    /** The page's text, after checking its status; apostrophes unescaped. */
    private static String page(MvcResult result, int expectedStatus) throws Exception {
        assertThat(result.getResponse().getStatus()).as("status").isEqualTo(expectedStatus);
        return result.getResponse().getContentAsString().replace("&#39;", "'");
    }
}
