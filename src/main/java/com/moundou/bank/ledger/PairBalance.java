package com.moundou.bank.ledger;

import java.util.Currency;
import java.util.UUID;

/**
 * One line of People (Dashboard 7.3): the viewer's balance with one person in one
 * currency, as {@code pair_net} stores it. {@code aNetMinor} is from member_a's side;
 * ViewerSide.balance(aNetMinor, viewerIsMemberA) turns it to the viewer's (8.3).
 */
public record PairBalance(
        UUID otherId,
        String otherName,
        boolean otherActive,
        Currency currency,
        long aNetMinor,
        boolean viewerIsMemberA) {
}
