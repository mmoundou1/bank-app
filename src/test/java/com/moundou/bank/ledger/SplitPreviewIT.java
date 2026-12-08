package com.moundou.bank.ledger;

import com.moundou.bank.ledger.EntryService.SplitPreview;
import com.moundou.bank.support.LedgerFixtures;
import com.moundou.bank.support.TestDatabase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Currency;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slow suite. The split preview of MB-11 (UI-7, T-Entry-11c): which line the entry form
 * shows under the amount while a member types a split bill. One test per row of the
 * scenario table agreed on 2026-12-06 (decisions on MB-11), in the table's order.
 *
 * <p>The service decides which of three answers applies and never words it:
 * {@code Hidden} (no line), {@code Error(messageKey)} (the same key Save would give), or
 * {@code Half(name, amountMinor, currency)}. The template turns those into English.
 *
 * <p>It needs the database because "is this one of my counterparties?" is answered by
 * the member list, as the form's own dropdown is (Auth.Roles-4).
 *
 * <p>Ama is signed in. Ben is one of her counterparties; Frank was one until he was
 * deactivated.
 */
@SpringBootTest
class SplitPreviewIT {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.migrateFromEmpty();
        registry.add("spring.datasource.url", TestDatabase::jdbcUrl);
        registry.add("spring.datasource.username", TestDatabase::username);
        registry.add("spring.datasource.password", TestDatabase::password);
    }

    static final Currency USD = Currency.getInstance("USD");
    static final Currency XAF = Currency.getInstance("XAF");

    @Autowired EntryService entries;

    JdbcClient jdbc;
    UUID ama;
    UUID ben;
    UUID frank;

    @BeforeEach
    void family() {
        jdbc = JdbcClient.create(TestDatabase.dataSource());
        jdbc.sql("TRUNCATE notification, transaction_status_history, transaction, allowed_email, member").update();
        LedgerFixtures ledger = new LedgerFixtures(jdbc);
        ama = ledger.member("Ama");
        ben = ledger.member("Ben");
        frank = ledger.member("Frank");
        jdbc.sql("UPDATE member SET status = 'deactivated' WHERE member_id = :id").param("id", frank).update();
    }

    // ---- helpers ------------------------------------------------------------------

    /** The form as it stands while Ama types: only the four fields the preview reads matter. */
    static EntryRequest form(boolean split, UUID person, String amount, String currency) {
        return new EntryRequest(person, null, amount, currency, null, null, split, false, UUID.randomUUID());
    }

    SplitPreview preview(boolean split, UUID person, String amount, String currency) {
        return entries.splitPreview(ama, form(split, person, amount, currency), Locale.ENGLISH);
    }

    static SplitPreview hidden() {
        return new SplitPreview.Hidden();
    }

    static SplitPreview error(String messageKey) {
        return new SplitPreview.Error(messageKey);
    }

    static SplitPreview half(String name, long amountMinor, Currency currency) {
        return new SplitPreview.Half(name, amountMinor, currency);
    }

    // ---- the scenario table ---------------------------------------------------------

    @Test
    void row1_splitNotTicked_showsNoLine() {   // nothing is being halved
        assertThat(preview(false, ben, "40.00", "USD")).isEqualTo(hidden());
    }

    @Test
    void row2_noPersonPickedYet_showsNoLine() {
        assertThat(preview(true, null, "40.00", "USD")).isEqualTo(hidden());
    }

    @Test
    void row3_anEvenBill_showsHalfOfIt() {   // T-Entry-7a
        assertThat(preview(true, ben, "40.00", "USD")).isEqualTo(half("Ben", 2000, USD));
    }

    @Test
    void row4_anOddCent_goesToTheMemberWhoPaid() {   // T-Entry-11c: $25.01 shows $12.51, before submission
        assertThat(preview(true, ben, "25.01", "USD")).isEqualTo(half("Ben", 1251, USD));
    }

    @Test
    void row5_halfOfOneCent_roundsUpToOneCent() {   // the half is computed, never "too precise"
        assertThat(preview(true, ben, "0.01", "USD")).isEqualTo(half("Ben", 1, USD));
    }

    @Test
    void row6_francsAreHalvedInWholeFrancs() {   // Ledger.Entry-11 in XAF's own unit
        assertThat(preview(true, ben, "2501", "XAF")).isEqualTo(half("Ben", 1251, XAF));
    }

    @Test
    void row7_francsHaveNoCents() {   // the currency decides the precision, so it is read first
        assertThat(preview(true, ben, "25.50", "XAF")).isEqualTo(error(Amounts.TOO_PRECISE));
    }

    @Test
    void row8_aFractionOfACent_isTheSameErrorAsSave() {   // Ledger.Entry-13
        assertThat(preview(true, ben, "12.345", "USD")).isEqualTo(error(Amounts.TOO_PRECISE));
    }

    @Test
    void row9_zero_isTheSameErrorAsSave() {   // Ledger.Entry-2
        assertThat(preview(true, ben, "0", "USD")).isEqualTo(error(Amounts.NOT_POSITIVE));
    }

    @Test
    void row10_notANumber_isTheSameErrorAsSave() {
        assertThat(preview(true, ben, "abc", "USD")).isEqualTo(error(Amounts.NOT_A_NUMBER));
    }

    @Test
    void row11_anEmptyAmountBox_showsNoLine_notSavesError() {   // not typed yet is not a mistake
        assertThat(preview(true, ben, "", "USD")).isEqualTo(hidden());
        assertThat(preview(true, ben, null, "USD")).isEqualTo(hidden());
    }

    @Test
    void row12_someoneWhoIsNotOneOfMyCounterparties_showsNoLine() {   // an id only a hand-made request carries
        assertThat(preview(true, UUID.randomUUID(), "40.00", "USD")).isEqualTo(hidden());
    }

    @Test
    void row13_myself_showsNoLine() {   // never in my own counterparty list
        assertThat(preview(true, ama, "40.00", "USD")).isEqualTo(hidden());
    }

    @Test
    void row14_aDeactivatedMember_showsNoLine() {   // not offered by the form either (Auth.Roles-4)
        assertThat(preview(true, frank, "40.00", "USD")).isEqualTo(hidden());
    }

    @Test
    void row15_aCurrencyTheAppDoesNotSupport_showsNoLine() {   // the dropdown offers only USD, XAF, EUR
        assertThat(preview(true, ben, "40.00", "GBP")).isEqualTo(hidden());
        assertThat(preview(true, ben, "40.00", "nonsense")).isEqualTo(hidden());
        assertThat(preview(true, ben, "40.00", null)).isEqualTo(hidden());
    }

    @Test
    void row16_anAmountBoxHoldingOnlySpaces_countsAsEmpty() {   // proposed 2026-12-06; see MB-11
        assertThat(preview(true, ben, "   ", "USD")).isEqualTo(hidden());
    }

    // ---- what the preview must never do ----------------------------------------------

    @Test
    void previewingWritesNothing() {   // it only reads; Save is still the only way to record
        preview(true, ben, "40.00", "USD");
        assertThat(jdbc.sql("SELECT count(*) FROM transaction").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM notification").query(Integer.class).single()).isZero();
    }
}