package com.moundou.bank.ledger;

import java.util.*;

/**
 * Fast suite. The two pure steps of the Dashboard (MB-15, MB-17), as specified on its
 * feature page (30572588): section 8.3 and Example 3. This is the specification for
 * ViewerSide: when every test passes, both steps are right.
 *
 * Job 1, ViewerSide.balance(aNetMinor, viewerIsMemberA): a pair_net amount is from
 * member_a's side; turn it to the viewer's side (positive: they owe you). The sign is
 * flipped because of whose side the number is from, never because it is negative.
 *
 * Job 2, ViewerSide.placeCorrections(oldestFirst): the approved records between two
 * people, in the query's order; each correction moves to directly under the record it
 * undoes, everything else keeps its place. A correction whose target is not in the
 * list is a bug, so it stops with an IllegalStateException rather than show a screen
 * whose lines don't add up to its balance.
 *
 * Rows are built by hand; nothing touches a database.
 */

public class ViewerSide {
    public static long balance(long aNetMinor, boolean viewerIsMemberA) {
        return viewerIsMemberA ? aNetMinor : -aNetMinor;
    }

    public static List<LedgerTransaction> placeCorrections(List<LedgerTransaction> given) {

        if (given == null || given.isEmpty()) {
            return List.of();
        }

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

