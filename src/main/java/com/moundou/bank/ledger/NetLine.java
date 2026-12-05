package com.moundou.bank.ledger;

import java.util.Currency;

/**
 * One of Home's net lines (Dashboard 7.5): the viewer's total in one currency, across
 * everyone, from the viewer's side. Positive: they are owed; negative: they owe; zero:
 * even (N5). In minor units until it is worded.
 */
public record NetLine(Currency currency, long netMinor) {
}
