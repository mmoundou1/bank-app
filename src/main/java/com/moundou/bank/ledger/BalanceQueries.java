package com.moundou.bank.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

/**
 * All the SQL behind the Dashboard (MB-15, MB-17): the five read-only queries of
 * section 8.2 of its feature page (30572588). Each is filtered by the viewer here, never
 * by the caller (SEC-2), and each list comes back in the order the screen shows it, with
 * a unique last key so the order never changes between loads.
 *
 * Names sort by {@code lower(display_name)}, so capitals typed into a display name never
 * change the order, whatever the database's collation (decided 2026-12-01).
 *
 * Specified by BalanceQueriesIT.
 */
@Repository
public class BalanceQueries {

    private final JdbcClient jdbc;

    public BalanceQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Home's net lines (7.5): one per currency in which the viewer has an approved
     * record, by currency code. No lines at all: N1, the all-square sentence.
     */
    public List<NetLine> netPositions(UUID viewer) {
        return jdbc.sql("""
                        SELECT currency, net_minor FROM member_net
                         WHERE member_id = :viewer
                         ORDER BY currency""")
                .param("viewer", viewer)
                .query((rs, n) -> new NetLine(Currency.getInstance(rs.getString("currency")),
                        rs.getLong("net_minor")))
                .list();
    }

    /**
     * Home's active loans (7.2): the viewer's Outstanding loans, made or received
     * (L1 to L3 are left out here), with the facts for L4 to L7. By currency code, then
     * oldest first, then the other person's name, then transaction id.
     */
    public List<ActiveLoan> activeLoans(UUID viewer) {
        return jdbc.sql("""
                        SELECT l.transaction_id, l.currency, l.amount_minor, l.transaction_date,
                               l.creditor_id = :viewer AS viewer_is_lender,
                               other.member_id AS other_id, other.display_name AS other_name,
                               lender.status = 'active' AS lender_active,
                               %s AS repayment_waiting,
                               l.amount_minor - %s AS owed_minor,
                               %s AS waiting_minor
                          FROM transaction l
                          JOIN member other  ON other.member_id = CASE WHEN l.creditor_id = :viewer
                                                                       THEN l.debtor_id ELSE l.creditor_id END
                          JOIN member lender ON lender.member_id = l.creditor_id
                         WHERE (l.creditor_id = :viewer OR l.debtor_id = :viewer)
                           AND %s
                         ORDER BY l.currency, l.transaction_date, lower(other.display_name), l.transaction_id"""
                        .formatted(TransactionRepository.everythingLeftIsWaiting("l"),
                                TransactionRepository.paidOn("l"),
                                TransactionRepository.waitingOn("l"),
                                TransactionRepository.isOutstandingLoan("l")))
                .param("viewer", viewer)
                .query((rs, n) -> new ActiveLoan(
                        rs.getObject("transaction_id", UUID.class),
                        Currency.getInstance(rs.getString("currency")),
                        rs.getLong("amount_minor"),
                        rs.getObject("transaction_date", LocalDate.class),
                        rs.getBoolean("viewer_is_lender"),
                        rs.getObject("other_id", UUID.class),
                        rs.getString("other_name"),
                        rs.getBoolean("lender_active"),
                        rs.getBoolean("repayment_waiting"),
                        rs.getLong("owed_minor"),
                        rs.getLong("waiting_minor")))
                .list();
    }

    /**
     * People (7.3): one line per person and currency the viewer has an approved record
     * with (P1 by the view itself), a deactivated member at zero left out (P3). By
     * currency code, then the size of the balance, largest first whichever way it runs,
     * then name, then member id.
     */
    public List<PairBalance> pairBalances(UUID viewer) {
        return jdbc.sql("""
                        SELECT other.member_id AS other_id, other.display_name AS other_name,
                               other.status = 'active' AS other_active,
                               p.currency, p.a_net_minor, p.member_a = :viewer AS viewer_is_member_a
                          FROM pair_net p
                          JOIN member other ON other.member_id = CASE WHEN p.member_a = :viewer
                                                                      THEN p.member_b ELSE p.member_a END
                         WHERE (p.member_a = :viewer OR p.member_b = :viewer)
                           AND (other.status = 'active' OR p.a_net_minor <> 0)
                         ORDER BY p.currency, abs(p.a_net_minor) DESC, lower(other.display_name), other.member_id""")
                .param("viewer", viewer)
                .query((rs, n) -> new PairBalance(
                        rs.getObject("other_id", UUID.class),
                        rs.getString("other_name"),
                        rs.getBoolean("other_active"),
                        Currency.getInstance(rs.getString("currency")),
                        rs.getLong("a_net_minor"),
                        rs.getBoolean("viewer_is_member_a")))
                .list();
    }

    /**
     * Whether the viewer shares at least one approved record with {@code other}, in any
     * currency (7.4, 8.4). False for an unknown id and for the viewer's own (A1 to A3);
     * true at zero, since a pair whose records cancel out keeps its row (A5, A6).
     */
    public boolean sharesApprovedRecord(UUID viewer, UUID other) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM pair_net
                                        WHERE member_a = LEAST(:viewer, :other)
                                          AND member_b = GREATEST(:viewer, :other))""")
                .param("viewer", viewer)
                .param("other", other)
                .query(Boolean.class).single();
    }

    /**
     * The person screen's records (Dashboard.Counterparty-2): every approved record
     * between the two, of any kind, grouped by currency code, oldest first within each
     * (decided 2026-12-01), then by when it was recorded and by id. ViewerSide then
     * places each correction under the record it undoes.
     */
    public List<LedgerTransaction> approvedRecordsBetween(UUID viewer, UUID other) {
        return jdbc.sql("SELECT " + TransactionRepository.COLUMNS + " FROM transaction"
                        + " WHERE status = 'approved'"
                        + "   AND ((creditor_id = :viewer AND debtor_id = :other)"
                        + "     OR (creditor_id = :other AND debtor_id = :viewer))"
                        + " ORDER BY currency, transaction_date, created_at, transaction_id")
                .param("viewer", viewer)
                .param("other", other)
                .query(TransactionRepository::mapRow).list();
    }
}
