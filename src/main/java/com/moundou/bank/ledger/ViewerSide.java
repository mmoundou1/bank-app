package com.moundou.bank.ledger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;

/**
 * The two pure steps of the Dashboard's person screens: a pair_net balance turned to
 * the viewer's side (8.3), and each correction placed under the record it undoes.
 * Pure code, no database. Called by DashboardService. Specified by ViewerSideTests.
 */

public final class ViewerSide {

    private ViewerSide() {}

    public static long balance(long aNetMinor, boolean viewerIsMemberA) {
        return viewerIsMemberA ? aNetMinor : -aNetMinor;
    }

    public static List<LedgerTransaction> placeCorrections(List<LedgerTransaction> given) {

        List<LedgerTransaction> originals = new ArrayList<>();
        Map<UUID, List<LedgerTransaction>> correctionsByTarget = new HashMap<>();

        // 1. Separate original transactions from corrections
        for (LedgerTransaction tx : given) {
            if (tx.correctsTransactionId() != null) {
                correctionsByTarget
                        .computeIfAbsent(tx.correctsTransactionId(), k -> new ArrayList<>())
                        .add(tx);
            } else {
                originals.add(tx);
            }
        }

        // 2. Rebuild the list with corrections placed right after their target
        List<LedgerTransaction> result = new ArrayList<>(given.size());
        for (LedgerTransaction original : originals) {
            result.add(original);

            List<LedgerTransaction> matchingCorrections = correctionsByTarget.remove(original.id());
            if (matchingCorrections != null) {
                result.addAll(matchingCorrections);
            }
        }

        // 3. Throw an error if any corrections pointed to a UUID not in the list
        if (!correctionsByTarget.isEmpty()) {
            List<UUID> orphanIds = correctionsByTarget.values().stream()
                    .flatMap(List::stream)
                    .map(LedgerTransaction::id)
                    .toList();

            throw new IllegalStateException(
                    "Orphaned correction(s) " + orphanIds +
                            " reference missing target transaction(s) " + correctionsByTarget.keySet()
            );
        }

        return result;

    }

}

