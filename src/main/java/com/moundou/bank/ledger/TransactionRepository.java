package com.moundou.bank.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Plain-SQL access to the {@code transaction} table (ADR-015). Every statement is
 * written out here so it can be reviewed, and the slow suite runs these same
 * statements against real Postgres.
 *
 * <h2>What this class is, and is not</h2>
 * It is the data access that the schema's integrity rules depend on: inserting a row,
 * locking a row, and deciding whether a loan is Outstanding. It holds no business
 * rules and no authorization. The services that call it (entry MB-11, approval MB-12,
 * repayment MB-13, history MB-14) own validation, the state machine and who may act.
 *
 * <h2>INT-5: why a lock and not a constraint</h2>
 * SRS 1.10 allows a loan at most one approved repayment <em>that has not been
 * reversed</em>. A reversed repayment stays approved forever in an append-only ledger,
 * so no unique index can express the rule. Instead, approving a repayment must, inside
 * one database transaction:
 * <ol>
 *   <li>{@link #lockForUpdate} the loan (the referenced row) first,</li>
 *   <li>then {@link #lockForUpdate} the repayment itself,</li>
 *   <li>check the repayment is still pending,</li>
 *   <li>check {@link #loanLifecycle} is {@link LoanLifecycle#OUTSTANDING},</li>
 *   <li>and only then {@link #recordDecision}.</li>
 * </ol>
 * Two concurrent approvals for the same loan now queue on step 1, and the second one
 * sees the first's committed approval in step 4 and is refused (T-Repay-8b,
 * Ledger.Repayment-10). The referenced row is always locked before the referencing one,
 * in every approval, so two approvals can never each hold the lock the other wants
 * (Technical Design 4).
 *
 * This relies on Postgres's default READ COMMITTED isolation, where every statement
 * sees everything committed before it started, including work committed while it was
 * waiting for the lock. Under REPEATABLE READ the check in step 4 would read a snapshot
 * taken before the wait and could approve a second repayment; do not raise the
 * isolation level on the approval transaction.
 *
 */
@Repository
public class TransactionRepository {

    static final String COLUMNS = """
            transaction_id, kind, creditor_id, debtor_id, amount_minor, currency,
            transaction_date, note, status, decline_reason, initiated_by, created_at,
            decided_at, settles_transaction_id, corrects_transaction_id,
            submission_key""";

    private final JdbcClient jdbc;

    public TransactionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a pending transaction. Status, created_at and decided_at take their
     * database defaults (pending, now(), null).
     *
     * A retried submission violates {@code transaction_submission_key}; the entry
     * service (MB-11) catches that and returns {@link #findBySubmissionKey}'s row as a
     * success (Ledger.Entry-14).
     */
    public void insert(NewTransaction t) {
        jdbc.sql("""
                INSERT INTO transaction (
                    transaction_id, kind, creditor_id, debtor_id, amount_minor, currency,
                    transaction_date, note, initiated_by, settles_transaction_id,
                    corrects_transaction_id, submission_key)
                VALUES (
                    :id, :kind, :creditor, :debtor, :amount, :currency,
                    :date, :note, :initiatedBy, :settles,
                    :corrects, :submissionKey)
                """)
                .param("id", t.id())
                .param("kind", t.kind().dbValue())
                .param("creditor", t.creditor())
                .param("debtor", t.debtor())
                .param("amount", t.amountMinor())
                .param("currency", t.currency().getCurrencyCode())
                .param("date", t.transactionDate())
                .param("note", t.note())
                .param("initiatedBy", t.initiatedBy())
                .param("settles", t.settlesTransactionId())
                .param("corrects", t.correctsTransactionId())
                .param("submissionKey", t.submissionKey())
                .update();
    }

    /**
     * Inserts a pending transaction unless this member has already submitted one with
     * the same submission key (Ledger.Entry-14, Technical Design D1).
     *
     * Returns true when the row was inserted, false when an earlier attempt already
     * created it; the caller then answers with {@link #findBySubmissionKey}.
     *
     * Why ON CONFLICT rather than catching the duplicate-key error: in Postgres a failed
     * statement aborts the whole transaction, so after a caught violation nothing more
     * could be done in it. ON CONFLICT turns the duplicate into an ordinary "0 rows".
     * It is also safe when two retries arrive together: the second waits for the first
     * to commit, then inserts nothing.
     */
    public boolean insertIfNew(NewTransaction t) {
        int inserted = jdbc.sql("""
                INSERT INTO transaction (
                    transaction_id, kind, creditor_id, debtor_id, amount_minor, currency,
                    transaction_date, note, initiated_by, settles_transaction_id,
                    corrects_transaction_id, submission_key)
                VALUES (
                    :id, :kind, :creditor, :debtor, :amount, :currency,
                    :date, :note, :initiatedBy, :settles,
                    :corrects, :submissionKey)
                ON CONFLICT ON CONSTRAINT transaction_submission_key DO NOTHING
                """)
                .param("id", t.id())
                .param("kind", t.kind().dbValue())
                .param("creditor", t.creditor())
                .param("debtor", t.debtor())
                .param("amount", t.amountMinor())
                .param("currency", t.currency().getCurrencyCode())
                .param("date", t.transactionDate())
                .param("note", t.note())
                .param("initiatedBy", t.initiatedBy())
                .param("settles", t.settlesTransactionId())
                .param("corrects", t.correctsTransactionId())
                .param("submissionKey", t.submissionKey())
                .update();
        return inserted == 1;
    }

    /**
     * Appends one row to the transition log (Data-5). {@code from} is null for the row
     * that records creation as pending. Call it in the same database transaction as the
     * change it records.
     */
    public void recordHistory(UUID transactionId, TransactionStatus from, TransactionStatus to, UUID actorId) {
        jdbc.sql("""
                INSERT INTO transaction_status_history (history_id, transaction_id, from_status, to_status, actor_id)
                VALUES (:id, :transactionId, :from, :to, :actor)""")
                .param("id", UUID.randomUUID())
                .param("transactionId", transactionId)
                .param("from", from == null ? null : from.dbValue())
                .param("to", to.dbValue())
                .param("actor", actorId)
                .update();
    }

    public Optional<LedgerTransaction> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction WHERE transaction_id = :id")
                .param("id", id)
                .query(TransactionRepository::mapRow)
                .optional();
    }

    /** The record an earlier attempt of the same submission created (Ledger.Entry-14). */
    public Optional<LedgerTransaction> findBySubmissionKey(UUID initiatedBy, UUID submissionKey) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction"
                        + " WHERE initiated_by = :initiatedBy AND submission_key = :key")
                .param("initiatedBy", initiatedBy)
                .param("key", submissionKey)
                .query(TransactionRepository::mapRow)
                .optional();
    }

    /**
     * Every transaction between two members, in any status and either direction, newest
     * first. For the administrator's audit view only (Auth.Roles-10); the caller checks
     * the role. Member-facing reads are always filtered by the member (SEC-2).
     */
    public List<LedgerTransaction> findBetween(UUID a, UUID b) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction"
                        + " WHERE (creditor_id = :a AND debtor_id = :b) OR (creditor_id = :b AND debtor_id = :a)"
                        + " ORDER BY created_at DESC, transaction_id")
                .param("a", a).param("b", b)
                .query(TransactionRepository::mapRow).list();
    }

    /**
     * The approved balance between two members in each currency, from {@code a}'s side:
     * positive means {@code b} owes {@code a}. Read from the pair_net view (Technical
     * Design 3), which stores each pair once, from the lower member id's side.
     */
    public Map<Currency, Long> pairBalances(UUID a, UUID b) {
        Map<Currency, Long> balances = new TreeMap<>(Comparator.comparing(Currency::getCurrencyCode));
        jdbc.sql("""
                SELECT currency, a_net_minor, member_a FROM pair_net
                 WHERE member_a = LEAST(:a, :b) AND member_b = GREATEST(:a, :b)""")
                .param("a", a).param("b", b)
                .query(rs -> {
                    long net = rs.getLong("a_net_minor");
                    boolean aIsLower = rs.getObject("member_a", UUID.class).equals(a);
                    balances.put(Currency.getInstance(rs.getString("currency").strip()), aIsLower ? net : -net);
                });
        return balances;
    }

    /**
     * Reads a row and holds a row lock on it until the surrounding database transaction
     * ends. Must be called inside a transaction; with autocommit the lock is released
     * as soon as the statement returns and protects nothing.
     *
     * Lock order: the referenced row (the loan a repayment settles, or the loan or
     * repayment a correction reverses) before the item being decided. See the class
     * comment and Technical Design 4.
     */
    public Optional<LedgerTransaction> lockForUpdate(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction WHERE transaction_id = :id FOR UPDATE")
                .param("id", id)
                .query(TransactionRepository::mapRow)
                .optional();
    }

    /**
     * Moves a pending row to a decided status. The {@code status = 'pending'} guard
     * makes a stale or repeated decision update nothing (Ledger.Approval-8, -9), so the
     * return value is 1 when it applied and 0 when the row had already been decided.
     *
     * The history row and outbox row that accompany every decision are written by the
     * approval service (MB-12) in the same transaction.
     */
    public int recordDecision(UUID id, TransactionStatus to, Instant at, String declineReason) {
        if (to == TransactionStatus.PENDING) {
            throw new IllegalArgumentException("A decision moves a row out of pending");
        }
        return jdbc.sql("""
                UPDATE transaction
                   SET status = :to, decided_at = :at, decline_reason = :reason
                 WHERE transaction_id = :id AND status = 'pending'
                """)
                .param("to", to.dbValue())
                .param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
                .param("reason", declineReason)
                .param("id", id)
                .update();
    }

    /**
     * Where an approved loan stands: Outstanding, Settled or Reversed (Technical Design 5,
     * SRS glossary). Computed from the ledger on every call, never stored.
     *
     * A compensating entry reverses a loan or a repayment, never another compensating
     * entry (Ledger.History-9, SRS 1.13), so each state is one plain question:
     * <ul>
     *   <li>Reversed: the loan has an approved compensating entry. This is final.</li>
     *   <li>Settled: otherwise, what is paid on it (see {@link #paidOn}) has reached its
     *       amount (SRS 1.20, CR-25: previously one approved repayment settled it).</li>
     *   <li>Outstanding: neither: something is still owed. That includes a loan paid in
     *       part, and one whose repayments were reversed (T-Repay-10a, T-Hist-9d).</li>
     * </ul>
     * Pending repayments and corrections do not count here: they are in
     * {@link #loanPosition}'s {@code waitingMinor}.
     *
     * Read it while holding the lock on the loan when the answer decides an approval
     * (Technical Design 4); otherwise a decision committed a moment later is not seen.
     */
    public LoanLifecycle loanLifecycle(UUID loanId) {
        Optional<LedgerTransaction> loan = findById(loanId);
        if (loan.isEmpty()
                || loan.get().kind() != TransactionKind.LOAN
                || loan.get().status() != TransactionStatus.APPROVED) {
            return LoanLifecycle.NOT_AN_APPROVED_LOAN;
        }
        if (hasApprovedCorrection(loanId)) {
            return LoanLifecycle.REVERSED;
        }
        boolean settled = jdbc.sql("SELECT " + paidOn("l") + " >= l.amount_minor"
                        + " FROM transaction l WHERE l.transaction_id = :loan")
                .param("loan", loanId)
                .query(Boolean.class)
                .single();
        return settled ? LoanLifecycle.SETTLED : LoanLifecycle.OUTSTANDING;
    }

    /**
     * Where one loan stands, as the three facts {@link LoanPosition} needs: its amount,
     * what is paid on it and what is waiting (SRS 1.20, CR-25; Loan settlement feature
     * page, 7.1). Empty unless {@code loanId} is an approved loan that has not been
     * reversed: a pending or reversed loan, or a row of another kind, has no position.
     *
     * Read it while holding the lock on the loan ({@link #lockForUpdate}) whenever the
     * answer decides something (Ledger.Repayment-5, -10; INT-5). Two submissions racing
     * for the same free amount then read it one after the other, never both at once.
     */
    public Optional<LoanPosition> loanPosition(UUID loanId) {
        return jdbc.sql("SELECT l.amount_minor, " + paidOn("l") + " AS paid_minor, "
                        + waitingOn("l") + " AS waiting_minor"
                        + " FROM transaction l"
                        + " WHERE l.transaction_id = :loan AND l.kind = 'loan' AND l.status = 'approved'"
                        + "   AND NOT EXISTS (SELECT 1 FROM transaction pc"
                        + "                    WHERE pc.corrects_transaction_id = l.transaction_id"
                        + "                      AND pc.status = 'approved')")
                .param("loan", loanId)
                .query((rs, n) -> new LoanPosition(rs.getLong("amount_minor"),
                        rs.getLong("paid_minor"), rs.getLong("waiting_minor")))
                .optional();
    }

    // ---- MB-12: the approval queue ------------------------------------------------------

    /**
     * Items waiting for {@code memberId}'s decision: pending rows they are a party to
     * but did not initiate, so they are the counterparty (Ledger.Approval-1, -3; UI-8).
     * Loans, repayments and compensating entries alike, oldest first.
     *
     * Filtered by the member here, not by the caller (SEC-2, Technical Design 3).
     */
    public List<LedgerTransaction> awaitingDecisionBy(UUID memberId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction"
                        + " WHERE status = 'pending'"
                        + "   AND (creditor_id = :me OR debtor_id = :me)"
                        + "   AND initiated_by <> :me"
                        + " ORDER BY created_at, transaction_id")
                .param("me", memberId)
                .query(TransactionRepository::mapRow).list();
    }

    /**
     * Items {@code memberId} initiated that are still pending: what they are waiting on
     * others for, and what they may cancel (Ledger.Approval-11, UC-12). Oldest first.
     */
    public List<LedgerTransaction> awaitingOthersFor(UUID memberId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction"
                        + " WHERE status = 'pending' AND initiated_by = :me"
                        + " ORDER BY created_at, transaction_id")
                .param("me", memberId)
                .query(TransactionRepository::mapRow).list();
    }

    // ---- MB-13: recording a repayment ---------------------------------------------------

    /**
     * The loans {@code borrowerId} can choose to repay (Ledger.Repayment-8, SRS 1.20):
     * approved loans on which they are the debtor that are Outstanding, that still have
     * something free to pay, and that have no correction of the loan waiting for a
     * decision. Oldest first.
     *
     * Outstanding means the same as {@link #loanLifecycle}: not reversed, and not yet
     * paid in full. A loan with repayments waiting stays on offer while something is left
     * free to pay (CR-25); one whose repayments were reversed is offered again
     * (T-Repay-10a). Hiding a loan is only what the form offers: a request posted directly
     * is refused by the service, under the loan lock (Ledger.Repayment-7, -10).
     *
     * Filtered by the borrower here, not by the caller (SEC-2).
     */
    public List<LedgerTransaction> outstandingLoansOwedBy(UUID borrowerId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction l"
                        + " WHERE " + isOutstandingLoan("l") + " AND l.debtor_id = :me"
                        + "   AND NOT " + everythingLeftIsWaiting("l")
                        + "   AND NOT " + hasCorrectionWaiting("l")
                        + " ORDER BY l.transaction_date, l.created_at, l.transaction_id")
                .param("me", borrowerId)
                .query(TransactionRepository::mapRow).list();
    }

    /**
     * SQL condition: the row aliased {@code loan} is an Outstanding loan (Data model &
     * ledger rules, the loan lifecycle; SRS 1.20): an approved loan, not reversed by an
     * approved correction, with less paid on it than its amount. A pending repayment or
     * correction changes nothing yet.
     *
     * The one place this is written in SQL, shared by the repayment form
     * ({@link #outstandingLoansOwedBy}) and Home's active loans
     * ({@code BalanceQueries.activeLoans}), so the two can't drift (Dashboard 8.2).
     */
    static String isOutstandingLoan(String loan) {
        return """
                (%1$s.kind = 'loan' AND %1$s.status = 'approved'
                 AND NOT EXISTS (SELECT 1 FROM transaction oc
                                  WHERE oc.corrects_transaction_id = %1$s.transaction_id
                                    AND oc.status = 'approved')
                 AND %2$s < %1$s.amount_minor)""".formatted(loan, paidOn(loan));
    }

    /**
     * SQL expression, in minor units: what is paid on the loan aliased {@code loan}. The
     * total of its approved repayments that have not themselves been reversed by an
     * approved correction; 0 when there are none (SRS 1.20, Appendix A, Outstanding).
     * {@link LoanPosition#paidMinor}.
     */
    static String paidOn(String loan) {
        return """
                COALESCE((SELECT SUM(pr.amount_minor) FROM transaction pr
                           WHERE pr.settles_transaction_id = %1$s.transaction_id
                             AND pr.kind = 'repayment' AND pr.status = 'approved'
                             AND NOT EXISTS (SELECT 1 FROM transaction prc
                                              WHERE prc.corrects_transaction_id = pr.transaction_id
                                                AND prc.status = 'approved')), 0)""".formatted(loan);
    }

    /**
     * SQL expression, in minor units: what is waiting on the loan aliased {@code loan}.
     * The total of its repayments Pending Approval; 0 when there are none (Ledger.Repayment-5).
     * {@link LoanPosition#waitingMinor}.
     */
    static String waitingOn(String loan) {
        return """
                COALESCE((SELECT SUM(wr.amount_minor) FROM transaction wr
                           WHERE wr.settles_transaction_id = %1$s.transaction_id
                             AND wr.kind = 'repayment' AND wr.status = 'pending'), 0)""".formatted(loan);
    }

    /**
     * SQL condition: nothing is left free to pay on the loan aliased {@code loan}, because
     * everything still owed is waiting for the lender (rule L6 on the Dashboard feature
     * page; {@link LoanPosition#freeToPayMinor} is 0). Before SRS 1.20 this was "any
     * repayment waiting", since one repayment always covered the whole loan.
     */
    static String everythingLeftIsWaiting(String loan) {
        return "(%2$s >= %1$s.amount_minor - %3$s)".formatted(loan, waitingOn(loan), paidOn(loan));
    }

    /**
     * SQL condition: a correction of the loan aliased {@code loan} itself is waiting for
     * a decision. Such a loan is not offered for repayment (Ledger.Repayment-8, SRS 1.20).
     */
    static String hasCorrectionWaiting(String loan) {
        return """
                EXISTS (SELECT 1 FROM transaction cw
                         WHERE cw.corrects_transaction_id = %1$s.transaction_id
                           AND cw.status = 'pending')""".formatted(loan);
    }

    // ---- MB-14: the history screen ------------------------------------------------------

    /**
     * Every transaction {@code memberId} is a party to, in any status and of any kind
     * (Ledger.History-1, -2). Newest first: by transaction date, then by when it was
     * recorded, then by id, so rows from the same moment keep the same order on every
     * load.
     *
     * Being a party means being creditor or debtor. The initiator is always one of the
     * two, so this also covers everything the member recorded.
     *
     * The target of every correction in the result is in the result too: a correction
     * is between the same two members as the row it reverses, so the caller can find it
     * here without another query.
     *
     * Filtered by the member here, not by the caller (Ledger.History-7, SEC-2).
     */
    public List<LedgerTransaction> historyFor(UUID memberId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction"
                        + " WHERE creditor_id = :me OR debtor_id = :me"
                        + " ORDER BY transaction_date DESC, created_at DESC, transaction_id DESC")
                .param("me", memberId)
                .query(TransactionRepository::mapRow).list();
    }

    /**
     * {@link #historyFor} narrowed to one other member: every transaction, in every
     * status, between {@code memberId} and {@code otherId}, in the same order. History's
     * {@code ?with={id}} (Dashboard, decided 2026-12-03). Empty for the member's own id.
     */
    public List<LedgerTransaction> historyBetween(UUID memberId, UUID otherId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction"
                        + " WHERE (creditor_id = :me AND debtor_id = :other)"
                        + "    OR (creditor_id = :other AND debtor_id = :me)"
                        + " ORDER BY transaction_date DESC, created_at DESC, transaction_id DESC")
                .param("me", memberId)
                .param("other", otherId)
                .query(TransactionRepository::mapRow).list();
    }

    /**
     * The rows that decide whether {@code targetId} can be undone (UndoRules): its
     * corrections, its repayments (only a loan has any), and the corrections of those
     * repayments. Any status, so the caller sees pending and declined rows too.
     *
     * Read after locking the target when submitting a correction. A repayment of a loan
     * is approved under the same lock (INT-5), so this sees one that was approved while
     * the request was waiting.
     */
    public List<LedgerTransaction> relatedTo(UUID targetId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM transaction"
                        + " WHERE corrects_transaction_id = :target"
                        + "    OR settles_transaction_id = :target"
                        + "    OR corrects_transaction_id IN (SELECT transaction_id FROM transaction"
                        + "                                    WHERE settles_transaction_id = :target)"
                        + " ORDER BY created_at, transaction_id")
                .param("target", targetId)
                .query(TransactionRepository::mapRow).list();
    }

    // ---- MB-12: approving a correction ----------------------------------------------------

    /**
     * Whether {@code targetId} already has an approved compensating entry (INT-6). Read
     * after locking the target, so a correction approved concurrently is seen.
     *
     * Check it before approving a correction: the partial index
     * {@code transaction_one_approved_correction} would also refuse the second one, but a
     * failed statement aborts the whole database transaction in Postgres, so it is the
     * safety net, not the check.
     */
    public boolean hasApprovedCorrection(UUID targetId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM transaction
                     WHERE corrects_transaction_id = :target AND status = 'approved')""")
                .param("target", targetId)
                .query(Boolean.class)
                .single();
    }

    /**
     * Whether a repayment of {@code loanId} is waiting for its lender's decision
     * (Ledger.Repayment-8; rule L6 on the Dashboard feature page). One of the three facts
     * RepaymentRules.check needs. Read under the loan's lock, so it can't change before
     * the caller has decided.
     */
    public boolean hasPendingRepayment(UUID loanId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM transaction
                     WHERE settles_transaction_id = :loan
                       AND kind = 'repayment' AND status = 'pending')""")
                .param("loan", loanId)
                .query(Boolean.class)
                .single();
    }

    static LedgerTransaction mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new LedgerTransaction(
                rs.getObject("transaction_id", UUID.class),
                TransactionKind.fromDb(rs.getString("kind")),
                rs.getObject("creditor_id", UUID.class),
                rs.getObject("debtor_id", UUID.class),
                rs.getLong("amount_minor"),
                Currency.getInstance(rs.getString("currency")),
                rs.getObject("transaction_date", java.time.LocalDate.class),
                rs.getString("note"),
                TransactionStatus.fromDb(rs.getString("status")),
                rs.getString("decline_reason"),
                rs.getObject("initiated_by", UUID.class),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("decided_at", OffsetDateTime.class)),
                rs.getObject("settles_transaction_id", UUID.class),
                rs.getObject("corrects_transaction_id", UUID.class),
                rs.getObject("submission_key", UUID.class));
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
