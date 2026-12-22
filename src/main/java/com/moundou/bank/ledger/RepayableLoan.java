package com.moundou.bank.ledger;

public record RepayableLoan(LedgerTransaction loan, LoanPosition position) {
}
