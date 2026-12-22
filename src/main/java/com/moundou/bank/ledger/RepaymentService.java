package com.moundou.bank.ledger;

import com.moundou.bank.NotPermittedException;
import com.moundou.bank.identity.Member;
import com.moundou.bank.identity.MemberDirectory;
import com.moundou.bank.notification.OutboxWriter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class RepaymentService {

    public sealed interface Outcome {

        record Recorded(LedgerTransaction transaction, boolean alreadyRecorded) implements Outcome { }
        record Rejected(Map<String, String> fieldErrors) implements Outcome { }
        record TooMuch(long freeToPayMinor, Currency currency) implements Outcome { }

    }

    public record RepaymentRequest(UUID loanId, String amountText, String currencyCode, UUID submissionKey) {}

    private final MemberDirectory members;
    private final TransactionRepository transactions;
    private final OutboxWriter outbox;
    private final Clock clock;

    RepaymentService(MemberDirectory members, TransactionRepository transactions, OutboxWriter outbox, Clock clock) {
        this.members = members;
        this.transactions = transactions;
        this.outbox = outbox;
        this.clock = clock;
    }

    public List<RepayableLoan> outstandingLoansOwedBy(UUID debtorId) {

        Member debtor = members.findById(debtorId).filter(Member::active)
                .orElseThrow(() -> new NotPermittedException(debtorId, "Member is inactive"));

        List<LedgerTransaction> outstandingLoansOwedBy = transactions.outstandingLoansOwedBy(debtor.id());

        Set<UUID> activeCreditorIds = outstandingLoansOwedBy.stream()
                .map(LedgerTransaction::creditor)
                .distinct()
                .filter(creditorId -> members.findById(creditorId)
                        .map(Member::active)
                        .orElse(false))
                .collect(Collectors.toSet());

        return outstandingLoansOwedBy.stream()
                .filter(tx -> activeCreditorIds.contains(tx.creditor()))
                .map(loan -> new RepayableLoan(loan, transactions.loanPosition(loan.id()).orElseThrow()))
                .toList();

    }

    public Optional<RepayableLoan> viewTransaction(UUID debtorId, UUID loanId) {

        Member debtor = members.findById(debtorId).filter(Member::active)
                .orElseThrow(() -> new NotPermittedException(debtorId, "Member is inactive"));
        // this.outstandingLoansOwedBy already leaves out loans whose lender is deactivated,
        // so only the loan asked for has to be picked out of it.
        return this.outstandingLoansOwedBy(debtorId).stream()
                .filter(entry -> entry.loan().id().equals(loanId))
                .findFirst();
    }

    @Transactional
    public Outcome submit(UUID actorId, RepaymentRequest repaymentRequest, Locale locale) {

        Objects.requireNonNull(repaymentRequest.submissionKey(), "submissionKey");

        UUID loanID = repaymentRequest.loanId();
        String amountText = repaymentRequest.amountText();
        String currencyText = repaymentRequest.currencyCode();
        Currency currency;
        long amount;
        List<LedgerTransaction> outstandingLoansOwedBy;
        Map<String, String> errors = new HashMap<>();

        Member member = members.findById(actorId).filter(Member::active)
                .orElseThrow(() -> new NotPermittedException(actorId, "Member is inactive"));

        LocalDate todaysDate = LocalDate.now(clock.withZone(member.timeZone()));

        try {
            currency = Currency.getInstance(currencyText);
        }
        catch (IllegalArgumentException | NullPointerException e) {
            errors.put("currency", "ledger.repayment.currency.mismatch");
            return new Outcome.Rejected(errors);
        }

        Optional<LedgerTransaction> optionalOfLockedItem = transactions.lockForUpdate(loanID);

        if (optionalOfLockedItem.isEmpty()) {
            errors.put("loan", "ledger.repayment.loan.notOutstanding");
            return new Outcome.Rejected(errors);
        }

        LedgerTransaction lockedItem = optionalOfLockedItem.get();
        Optional<LedgerTransaction> earlier = transactions
                .findBySubmissionKey(actorId, repaymentRequest.submissionKey());
        if (earlier.isPresent()) {
            return new Outcome.Recorded(earlier.get(), true);
        }

        // The rules are about a loan. Anything else named in the request (a repayment,
        // a correction) is refused here, before its parties could be mistaken for a
        // borrower and a lender.
        if (lockedItem.kind() != TransactionKind.LOAN) {
            errors.put("loan", "ledger.repayment.loan.notOutstanding");
            return new Outcome.Rejected(errors);
        }

        Optional<LoanPosition> position = transactions.loanPosition(loanID);
        if (position.isEmpty()) {
            errors.put("loan", "ledger.repayment.loan.notOutstanding");
            return new Outcome.Rejected(errors);
        }
        LoanPosition loanPosition = position.get();

        // The three facts, read under the loan's lock, then one question to RepaymentRules,
        // the same one Home asks for its Repay link (rules L4 to L7), so the two can't disagree.
        boolean viewerIsBorrower = lockedItem.debtor().equals(actorId);
        boolean lenderActive = members.findById(lockedItem.creditor()).map(Member::active).orElse(false);
        boolean repaymentWaiting = loanPosition.freeToPayMinor() == 0;

        String refusal = switch (RepaymentRules.check(viewerIsBorrower, lenderActive, repaymentWaiting)) {
            case REPAY -> null;                                                        // carry on
            case LENDER_DEACTIVATED -> "ledger.repayment.loan.lenderDeactivated";      // Ledger.Repayment-11
            case NONE, REPAYMENT_WAITING -> "ledger.repayment.loan.notOutstanding";    // not the borrower; T-Repay-8e
        };
        if (refusal != null) {
            errors.put("loan", refusal);
            return new Outcome.Rejected(errors);
        }

        // Still needed: RepaymentRules doesn't know whether the loan is approved and not
        // already settled or reversed. That is the Outstanding test, in the query.
        outstandingLoansOwedBy = transactions.outstandingLoansOwedBy(actorId);

        if (outstandingLoansOwedBy.stream().noneMatch(t -> t.id().equals(loanID))) {
            errors.put("loan", "ledger.repayment.loan.notOutstanding");
            return new Outcome.Rejected(errors);
        }

        switch(Amounts.parse(amountText, currency, locale)) {

            case Amounts.Parsed.Ok ok -> amount = ok.minorUnits();
            case Amounts.Parsed.Invalid invalid -> {
                errors.put("amount", invalid.messageKey());
                return new Outcome.Rejected(errors);
            }

        }

        if (!currency.equals(lockedItem.currency())) {
            errors.put("currency", "ledger.repayment.currency.mismatch");
            return new Outcome.Rejected(errors);
        }

        if (!loanPosition.allows(amount)) {
            return new Outcome.TooMuch(loanPosition.freeToPayMinor(), currency);
        }

        NewTransaction repayment = new NewTransaction(UUID.randomUUID(),
                TransactionKind.REPAYMENT,
                actorId,
                lockedItem.creditor(),
                amount,
                currency,
                todaysDate,
                null,
                actorId,
                loanID,
                null,
                repaymentRequest.submissionKey());

        if (!transactions.insertIfNew(repayment)) {
            return new Outcome.Recorded(
                    transactions.findBySubmissionKey(repayment.initiatedBy(), repayment.submissionKey()).orElseThrow(),
                                                                                                    true);
        }

        transactions.recordHistory(repayment.id(), null, TransactionStatus.PENDING, repayment.initiatedBy());
        UUID counterparty = repayment.initiatedBy().equals(repayment.creditor()) ?
                                                                            repayment.debtor() : repayment.creditor();
        outbox.enqueue(repayment.id(), counterparty, OutboxWriter.AlertKind.PENDING_ALERT);

        return new Outcome.Recorded(transactions.findById(repayment.id()).orElseThrow(), false);

    }

}
