package com.moundou.bank.ledger;

import java.util.List;

/**
 * Whether a record can be undone by a compensating entry, and if not, why
 * (Ledger.History-9, -11, -12; INT-6). Pure code: no database, no actor. The answer is a
 * fact about the record, the same for both of its members.
 *
 * Used twice, so the history's "Undo this record" link and the submit can never
 * disagree: the history asks for every row, and the submit asks again after locking
 * the target.
 *
 * Specified by UndoRulesTests.
 */
public final class UndoRules {

    private UndoRules() {
    }

    /**
     * The answer: undoable, or refused with the message key that says why.
     */
    public sealed interface Check {
        record Undoable() implements Check {
        }

        record Refused(String messageKey) implements Check {
        }
    }

    /**
     * @param target  the record to undo
     * @param related rows that may point at it: its corrections, and for a loan its
     *                repayments and their corrections. Rows that point elsewhere are
     *                ignored, so the history can pass its whole list.
     * @param bothPartiesActive whether both members' accounts are active
     */
    public static Check check(LedgerTransaction target, List<LedgerTransaction> related, boolean bothPartiesActive) {

        if (target.kind() == TransactionKind.COMPENSATING)
            return new Check.Refused("ledger.history.undo.isCorrection");


        if (target.status() != TransactionStatus.APPROVED)
            return new Check.Refused("ledger.history.undo.notApproved");

        if (isUndone(target, related))
            return new Check.Refused("ledger.history.correction.alreadyCorrected");

        if (!bothPartiesActive)
            return new Check.Refused("ledger.history.undo.otherMemberDeactivated");

        if (target.kind() == TransactionKind.LOAN) {
            boolean blockingRepayment = related.stream()
                    .anyMatch(tx -> tx.kind() == TransactionKind.REPAYMENT
                            && target.id().equals(tx.settlesTransactionId())
                            && (tx.status() == TransactionStatus.PENDING
                            || (tx.status() == TransactionStatus.APPROVED
                            && !isUndone(tx, related))));
            if (blockingRepayment)
                return new Check.Refused("ledger.history.correction.conflictsWithRepayment");
        }

        return new Check.Undoable();
    }

    /**
     * Whether an approved correction points at {@code row}. Used for the target
     * (question 3) and for each of a loan's repayments (question 5): one rule, two rows.
     * A correction points with correctsTransactionId; settlesTransactionId is only ever
     * set on a repayment.
     */
    private static boolean isUndone(LedgerTransaction row, List<LedgerTransaction> related) {
        return related.stream()
                .anyMatch(tx -> tx.kind() == TransactionKind.COMPENSATING
                        && tx.status() == TransactionStatus.APPROVED
                        && row.id().equals(tx.correctsTransactionId()));
    }

}
