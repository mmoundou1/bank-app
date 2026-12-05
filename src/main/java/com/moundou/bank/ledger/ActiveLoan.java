package com.moundou.bank.ledger;

import java.time.LocalDate;
import java.util.Currency;
import java.util.UUID;

/**
 * One of Home's active loans (Dashboard 7.2): an Outstanding loan the viewer made or
 * received, with the facts RepaymentRules needs to decide what it shows in place of
 * Repay ({@code viewerIsLender}, {@code lenderActive}, {@code repaymentWaiting}).
 */
public record ActiveLoan(
        UUID transactionId,
        Currency currency,
        long amountMinor,
        LocalDate transactionDate,
        boolean viewerIsLender,
        UUID otherId,
        String otherName,
        boolean lenderActive,
        boolean repaymentWaiting) {
}
