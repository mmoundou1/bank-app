package com.moundou.bank.i18n;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fast suite. The SRS specifies the exact wording of several messages. They live in
 * messages.properties (ADR-014, I18N-1), so this test is what stops the wording drifting
 * from the requirement: change the text through change control, then here.
 */
class SrsMessageTests {

    /** Message key -> exact text required by SRS 1.10 (requirement tag in the comment). */
    private static final Map<String, String> REQUIRED = Map.of(
            "ledger.entry.amount.notPositive", "Amount must be greater than zero",                                    // Ledger.Entry-2
            "ledger.entry.counterparty.self", "Counterparty cannot be yourself",                                      // Ledger.Entry-3
            "ledger.repayment.currency.mismatch", "Repayment must be in the loan's currency",                          // Ledger.Repayment-9
            "ledger.repayment.loan.notOutstanding", "This loan is no longer outstanding",                              // Ledger.Repayment-10
            "ledger.approval.notPending", "Transaction no longer pending",                                             // Ledger.Approval-9
            "ledger.history.correction.conflictsWithRepayment",
            "This correction conflicts with a repayment on the same loan. Reverse the repayment first.",            // Ledger.History-11 (SRS 1.13)
            "dashboard.offline", "Offline — showing last known state",                                            // Dashboard.Net-5
            "admin.lastAdministrator", "The family must always have an active administrator"                         // Auth.Roles-12
    );

    static Properties loadBundle() throws IOException {
        Properties bundle = new Properties();
        try (InputStream in = SrsMessageTests.class.getResourceAsStream("/messages.properties")) {
            assertThat(in).as("messages.properties on the classpath").isNotNull();
            bundle.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        return bundle;
    }

    @Test
    void srsMandatedMessagesMatchTheRequirementWordForWord() throws IOException {
        Properties bundle = loadBundle();
        REQUIRED.forEach((key, text) ->
                assertThat(bundle.getProperty(key)).as("message %s", key).isEqualTo(text));
    }

    /**
     * Ledger.Repayment-7 (SRS 1.20, CR-25) has an amount in it. The bundle writes it as
     * {0} and the apostrophe as '' (a message with an argument goes through
     * MessageFormat), so it is compared after formatting, with the SRS's own "{amount}".
     */
    @Test
    void theRepaymentAmountMessageMatchesTheRequirementOnceFormatted() throws IOException {
        String raw = loadBundle().getProperty("ledger.repayment.amount.tooMuch");
        assertThat(java.text.MessageFormat.format(raw, "{amount}"))
                .isEqualTo("Repayment can't be more than {amount} still to pay on this loan.");
    }

    @Test
    void noMessageIsBlank() throws IOException {
        Properties bundle = loadBundle();
        bundle.stringPropertyNames().forEach(key ->
                assertThat(bundle.getProperty(key)).as("message %s", key).isNotBlank());
    }
}
