package com.moundou.bank.ledger;

import com.moundou.bank.BankApplication;
import com.moundou.bank.NotPermittedException;
import com.moundou.bank.support.LedgerFixtures;
import com.moundou.bank.support.TestDatabase;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.EdgeCasesMode;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.RandomDistribution;
import net.jqwik.api.ShrinkingMode;
import net.jqwik.api.Tuple;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.BeforeContainer;
import net.jqwik.api.lifecycle.BeforeTry;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slow suite. T-Int-7a: the zero-sum invariant (INT-7), exercised by random sequences as
 * INT-3 requires. It replaces the scaffold MB-8 left in September (ZeroSumPropertyTest),
 * which checked an in-memory model; this drives the real services on real Postgres.
 *
 * jqwik writes a random script of family activity: entries (some split, some sent twice
 * with the same submission key), approvals, declines, cancellations, repayments and
 * undos, across USD, XAF and EUR. Each step goes through the service the screen calls.
 * After every step, each currency's net positions (member_net) must add up to exactly zero,
 * and two rules that the services' mistakes would break must hold (see loansCountedWrongly).
 *
 * Many steps are refused - approving an item that was cancelled, repaying a loan that is
 * already settled, an outsider undoing someone else's record. A refusal is the app doing
 * its job, so it never fails this test; the property is only that the books balance,
 * whatever was accepted or refused. Whether each refusal says the right thing is for the
 * example tests (T-Approval-9a and the rest). Any exception other than NotPermittedException
 * is a bug and fails the try.
 *
 * Steps name records by how far back they were saved ("record 0" is the latest, "record 2"
 * the one two before it), since the script is written before any row exists, and name the actor by their part in that
 * record (its initiator, the other party, or the member outside it). When a script breaks
 * a rule, the failure tells the story of the steps the app accepted, in order, with the
 * records they saved: refused steps changed nothing, so that story is the reproduction.
 */
class ZeroSumPropertyIT {

    static final List<String> NAMES = List.of("Ama", "Ben", "Chloe");
    static final List<Currency> CURRENCIES =
            List.of(Currency.getInstance("USD"), Currency.getInstance("XAF"), Currency.getInstance("EUR"));

    static ConfigurableApplicationContext app;
    static JdbcClient jdbc;
    static EntryService entries;
    static DualConfirmationService decisions;
    static RepaymentService repayments;
    static CompensationService undos;
    static TransactionRepository transactions;

    /** One application for every try: starting Spring once per try would take minutes. */
    @BeforeContainer
    static void startTheApplication() {
        TestDatabase.migrateFromEmpty();
        // As command-line arguments, which outrank application.yml's ${DATABASE_URL}.
        List<String> settings = new ArrayList<>(List.of(
                "--spring.datasource.url=" + TestDatabase.jdbcUrl(),
                "--bank.notification.worker-enabled=false",
                "--server.port=0"));                              // a free port: the security setup needs a web app
        if (TestDatabase.username() != null) {                    // null when IT_DATABASE_URL names the user
            settings.add("--spring.datasource.username=" + TestDatabase.username());
            settings.add("--spring.datasource.password=" + TestDatabase.password());
        }
        app = new SpringApplicationBuilder(BankApplication.class)
                .run(settings.toArray(String[]::new));
        jdbc = JdbcClient.create(TestDatabase.dataSource());
        entries = app.getBean(EntryService.class);
        decisions = app.getBean(DualConfirmationService.class);
        repayments = app.getBean(RepaymentService.class);
        undos = app.getBean(CompensationService.class);
        transactions = app.getBean(TransactionRepository.class);
    }

    @AfterContainer
    static void stopTheApplication() {
        if (app != null) {
            app.close();
        }
    }

    List<UUID> members;
    /** Every record saved so far, in order: what "record n" refers to. */
    List<UUID> records;
    UUID lastEntryKey;
    int accepted;

    @BeforeTry
    void anEmptyLedgerAndThreeMembers() {
        jdbc.sql("TRUNCATE notification, transaction_status_history, transaction, allowed_email, member CASCADE").update();
        LedgerFixtures fixtures = new LedgerFixtures(jdbc);
        members = NAMES.stream().map(fixtures::member).toList();
        records = new ArrayList<>();
        lastEntryKey = null;
        accepted = 0;
    }

    // No edge cases: a one-step script is not an interesting edge. No shrinking: a script
    // whose steps name earlier records does not shrink well (deleting a step changes what
    // later ones point at), so a failure reports the story of what was accepted instead.
    @Property(tries = 200, edgeCases = EdgeCasesMode.NONE, shrinking = ShrinkingMode.OFF)
    void netPositionsSumToZeroInEveryCurrencyAfterEveryStep(@ForAll("scripts") List<Step> script) {
        List<String> story = new ArrayList<>();
        for (int i = 0; i < script.size(); i++) {
            Step step = script.get(i);
            try {
                String done = perform(step);
                if (done != null) {
                    story.add("step " + (i + 1) + ": " + done);
                }
            } catch (NotPermittedException refused) {
                // A refusal (403): allowed, like any other. The books must still balance.
            }
            String when = "after step %d of %d, %s. What the app accepted, in order:%n  %s"
                    .formatted(i + 1, script.size(), step, String.join(System.lineSeparator() + "  ", story));
            assertThat(sumsByCurrency()).as(when)
                    .allSatisfy((currency, sum) -> assertThat(sum).as(currency).isZero());
            assertThat(loansCountedWrongly()).as(when).isEmpty();
            assertThat(peopleDisagreeingWithTheNet()).as(when).isEmpty();
        }

        // The property is only worth something if the scripts reach the interesting states:
        // most must get something approved, and some a repayment or an undo.
        Statistics.label("something approved").collect(accepted > 0)
                .coverage(c -> c.check(true).percentage(p -> p >= 65));
        Statistics.label("a repayment or an undo approved").collect(approvedBeyondLoans())
                .coverage(c -> c.check(true).percentage(p -> p >= 10));
    }

    private boolean approvedBeyondLoans() {
        return jdbc.sql("SELECT count(*) FROM transaction WHERE kind <> 'loan' AND status = 'approved'")
                .query(Integer.class).single() > 0;
    }

    /** Each currency's sum of net positions. Empty until something is approved. */
    private Map<String, Long> sumsByCurrency() {
        return jdbc.sql("SELECT currency, SUM(net_minor) FROM member_net GROUP BY currency")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /*
     * member_net adds every approved row to its creditor and takes it from its debtor, so
     * its zero-sum can only break if the view itself is wrong. The services' mistakes do not
     * show there: a loan repaid twice still balances. So two more rules are checked at the
     * same point, the ones those mistakes would break.
     */

    /**
     * INT-5: no loan is repaid twice over, and none is both Settled and Reversed. A
     * repayment counts while it is approved and not itself undone.
     */
    private List<String> loansCountedWrongly() {
        return jdbc.sql("""
                WITH counting AS (
                    SELECT r.settles_transaction_id AS loan_id
                      FROM transaction r
                     WHERE r.kind = 'repayment' AND r.status = 'approved'
                       AND NOT EXISTS (SELECT 1 FROM transaction c
                                        WHERE c.corrects_transaction_id = r.transaction_id AND c.status = 'approved'))
                SELECT 'loan ' || loan_id || ' repaid ' || count(*) || ' times'
                  FROM counting GROUP BY loan_id HAVING count(*) > 1
                UNION ALL
                SELECT 'loan ' || loan_id || ' both repaid and undone'
                  FROM counting
                 WHERE EXISTS (SELECT 1 FROM transaction c
                                WHERE c.corrects_transaction_id = counting.loan_id AND c.status = 'approved')
                """).query(String.class).list();
    }

    /**
     * Dashboard.Counterparty-1 (T-Cpty-1b): each member's balances with each person, in one
     * currency, add up to their net figure. Read from both views, so a mistake in either shows.
     */
    private List<String> peopleDisagreeingWithTheNet() {
        return jdbc.sql("""
                WITH by_people AS (
                    SELECT member_id, currency, SUM(net) AS net_minor
                      FROM (SELECT member_a AS member_id, currency,  a_net_minor AS net FROM pair_net
                            UNION ALL
                            SELECT member_b,             currency, -a_net_minor        FROM pair_net) sides
                     GROUP BY member_id, currency)
                SELECT coalesce(p.member_id, m.member_id) || ' ' || coalesce(p.currency, m.currency)
                       || ': people ' || coalesce(p.net_minor, 0) || ', net ' || coalesce(m.net_minor, 0)
                  FROM by_people p FULL JOIN member_net m USING (member_id, currency)
                 WHERE coalesce(p.net_minor, 0) <> coalesce(m.net_minor, 0)
                """).query(String.class).list();
    }

    // ---- the script -------------------------------------------------------------------

    /** Who acts on a record, by their part in it. */
    enum Who { INITIATOR, OTHER_PARTY, OUTSIDER }

    sealed interface Step { }

    /** Member {@code by} records an entry with {@code with}; {@code again} resends the previous form's key. */
    record Enter(int by, int with, EntryRequest.Role role, long amountMinor, int currency, boolean split,
                 boolean again) implements Step {
        @Override
        public String toString() {
            return NAMES.get(by) + (role == EntryRequest.Role.LENDER ? " lends " : " borrows ")
                    + amountText(amountMinor, CURRENCIES.get(currency)) + " " + CURRENCIES.get(currency) + (role == EntryRequest.Role.LENDER ? " to " : " from ")
                    + NAMES.get(with) + (split ? " (split)" : "") + (again ? " (same key as before)" : "");
        }
    }

    record Approve(Who who, int record) implements Step { }

    record Decline(Who who, int record) implements Step { }

    record Cancel(Who who, int record) implements Step { }

    /** Repays record n in full: its amount and currency, so a loan's repayment can be accepted. */
    record Repay(Who who, int record) implements Step { }

    record Undo(Who who, int record) implements Step { }

    @Provide
    Arbitrary<List<Step>> scripts() {
        Arbitrary<Integer> member = Arbitraries.integers().between(0, NAMES.size() - 1);
        Arbitrary<Integer> record = Arbitraries.integers().between(0, 5);
        // Mostly the member who can act (the other party approves, declines, repays), but
        // initiators and outsiders too, so the refusals are exercised alongside.
        Arbitrary<Who> who = Arbitraries.frequency(
                Tuple.of(1, Who.INITIATOR), Tuple.of(3, Who.OTHER_PARTY), Tuple.of(1, Who.OUTSIDER));
        // The counterparty is never the member themselves: that refusal has its own example test (T-Entry-3a).
        Arbitrary<Integer> otherThanBy = Arbitraries.integers().between(1, NAMES.size() - 1);

        Arbitrary<Step> enter = Combinators.combine(
                        member, otherThanBy, Arbitraries.of(EntryRequest.Role.class),
                        Arbitraries.longs().between(1, 5_000),
                        Arbitraries.integers().between(0, CURRENCIES.size() - 1),
                        Arbitraries.of(false, false, true),                          // a split, one time in three
                        Arbitraries.of(false, false, false, false, true))            // a resend, one time in five
                .as((by, offset, role, amount, currency, split, again) ->
                        new Enter(by, (by + offset) % NAMES.size(), role, amount, currency, split, again));
        Arbitrary<Step> approve = Combinators.combine(who, record).as(Approve::new);
        Arbitrary<Step> decline = Combinators.combine(who, record).as(Decline::new);
        Arbitrary<Step> cancel = Combinators.combine(who, record).as(Cancel::new);
        Arbitrary<Step> repay = Combinators.combine(who, record).as(Repay::new);
        Arbitrary<Step> undo = Combinators.combine(who, record).as(Undo::new);

        return Arbitraries.frequencyOf(
                        Tuple.of(4, enter), Tuple.of(5, approve), Tuple.of(1, decline),
                        Tuple.of(1, cancel), Tuple.of(2, repay), Tuple.of(2, undo))
                .list().ofMinSize(1).ofMaxSize(60)
                // jqwik favours short lists, which rarely get as far as a repayment; spread
                // the lengths evenly instead. A failing script still shrinks down to one step.
                .withSizeDistribution(RandomDistribution.uniform());
    }

    // ---- performing a step through the services --------------------------------------

    /** What the step did, for the story, or null when the app refused it (nothing changed). */
    private String perform(Step step) {
        return switch (step) {
            case Enter e -> {
                UUID key = e.again() && lastEntryKey != null ? lastEntryKey : UUID.randomUUID();
                lastEntryKey = key;
                Currency currency = CURRENCIES.get(e.currency());
                EntryRequest request = new EntryRequest(members.get(e.with()), e.role(),
                        amountText(e.amountMinor(), currency), currency.getCurrencyCode(),
                        null, null, e.split(), key);
                yield entries.submit(members.get(e.by()), request, Locale.ENGLISH)
                        instanceof EntryService.Outcome.Recorded saved && !saved.alreadyRecorded()
                        ? e + ": saved as " + remember(saved.transaction())
                        : null;
            }
            case Approve a -> on(a.record(), t -> {
                UUID actor = actor(a.who(), t);
                if (decisions.approve(actor, t.id()) instanceof DualConfirmationService.Outcome.Recorded) {
                    accepted++;
                    return name(actor) + " approves " + label(t);
                }
                return null;
            });
            case Decline d -> on(d.record(), t -> {
                UUID actor = actor(d.who(), t);
                return decisions.decline(actor, t.id(), null) instanceof DualConfirmationService.Outcome.Recorded
                        ? name(actor) + " declines " + label(t) : null;
            });
            case Cancel c -> on(c.record(), t -> {
                UUID actor = actor(c.who(), t);
                return decisions.cancel(actor, t.id()) instanceof DualConfirmationService.Outcome.Recorded
                        ? name(actor) + " cancels " + label(t) : null;
            });
            case Repay r -> on(r.record(), t -> {
                UUID actor = actor(r.who(), t);
                var request = new RepaymentService.RepaymentRequest(t.id(),
                        amountText(t.amountMinor(), t.currency()), t.currency().getCurrencyCode(), UUID.randomUUID());
                return repayments.submit(actor, request, Locale.ENGLISH)
                        instanceof RepaymentService.Outcome.Recorded saved && !saved.alreadyRecorded()
                        ? name(actor) + " repays " + label(t) + ": saved as " + remember(saved.transaction()) : null;
            });
            case Undo u -> on(u.record(), t -> {
                UUID actor = actor(u.who(), t);
                return undos.compensation(actor, t.id(), null, UUID.randomUUID())
                        instanceof CompensationService.Outcome.Recorded saved && !saved.alreadyRecorded()
                        ? name(actor) + " undoes " + label(t) + ": saved as " + remember(saved.transaction()) : null;
            });
        };
    }

    /**
     * Runs the step on record n back from the latest, as it stands now; a step naming more
     * records than exist does nothing. Counting back keeps most steps on something recent,
     * which is likelier still pending, and lets jqwik delete earlier steps while shrinking
     * without changing what later ones point at. (Numbers that wrapped around instead moved
     * the bug from record to record as steps were deleted, and nothing shrank.)
     */
    private String on(int back, java.util.function.Function<LedgerTransaction, String> action) {
        return back < records.size()
                ? action.apply(transactions.findById(records.get(records.size() - 1 - back)).orElseThrow())
                : null;
    }

    /** Keeps a newly saved record, and returns the label the story calls it by. */
    private String remember(LedgerTransaction saved) {
        records.add(saved.id());
        return label(saved);
    }

    /** "#3 (repayment of 12.34 USD)": its place in the order saved, counting from 1. */
    private String label(LedgerTransaction t) {
        return "#" + (records.indexOf(t.id()) + 1) + " (" + t.kind().dbValue() + " of "
                + amountText(t.amountMinor(), t.currency()) + " " + t.currency() + ")";
    }

    private String name(UUID member) {
        return NAMES.get(members.indexOf(member));
    }

    /** The member with that part in the record. */
    private UUID actor(Who who, LedgerTransaction t) {
        UUID initiator = t.initiatedBy();
        UUID other = initiator.equals(t.creditor()) ? t.debtor() : t.creditor();
        return switch (who) {
            case INITIATOR -> initiator;
            case OTHER_PARTY -> other;
            case OUTSIDER -> members.stream().filter(m -> !m.equals(initiator) && !m.equals(other)).findFirst().orElseThrow();
        };
    }

    /** Minor units as a member would type them: 1234 -> "12.34"; XAF, with no minor unit, as is. */
    static String amountText(long minor, Currency currency) {
        int digits = currency.getDefaultFractionDigits();
        if (digits == 0) {
            return Long.toString(minor);
        }
        long unit = (long) Math.pow(10, digits);
        return (minor / unit) + "." + String.format("%0" + digits + "d", minor % unit);
    }
}
