package com.moundou.bank.ledger;

import com.moundou.bank.NotPermittedException;
import com.moundou.bank.identity.Member;
import com.moundou.bank.identity.MemberDirectory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

@Service
public class DashboardService {

    private final BalanceQueries queries;
    private final DualConfirmationService dualConfirmationService;
    private final MemberDirectory members;
    private final NetPositionCache cache;
    private final TransactionTemplate snapshot;  // CHANGED: was the transaction manager itself

    public sealed interface Net {
        record Live(List<NetLine>  lines) implements Net {}
        record Cached(List<NetLine> lines) implements Net {}
        record Unavailable() implements Net {}
    }

    public record Home(Net net, Optional<DualConfirmationService.TransactionQueue> queue, Optional<List<HomeLoan>> loans) {}
    public record HomeLoan(ActiveLoan loan, LoanAction action) {}
    public record PersonLine(UUID otherId, String otherName, boolean otherActive, Currency currency, long balanceMinor) {}
    public record PersonScreen(UUID otherId, String otherName, boolean otherActive,
                                                                    boolean cannotSettle, List<CurrencyGroup> groups) {}
    public record CurrencyGroup(Currency currency, long balanceMinor, List<LedgerTransaction> records) {}


    public DashboardService(BalanceQueries queries, DualConfirmationService dualConfirmationService,
                            MemberDirectory members, NetPositionCache cache,
                                                                        PlatformTransactionManager transactionManager) {
        this.queries = queries;
        this.dualConfirmationService = dualConfirmationService;
        this.members = members;
        this.cache = cache;
        // ADDED: one read-only REPEATABLE READ snapshot per screen (8.5). Opened in code,
        // not with @Transactional, so that home's try can catch a database that is down.
        this.snapshot = new TransactionTemplate(transactionManager);
        this.snapshot.setReadOnly(true);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public Home home(UUID viewer) {

        try {                                                                        // CHANGED: the try covers every read

            return snapshot.execute(status -> {                                      // ADDED: every read in one snapshot

                DualConfirmationService.TransactionQueue queue = dualConfirmationService.queue(viewer);
                List<NetLine> lines = queries.netPositions(viewer);
                List<ActiveLoan> loans = queries.activeLoans(viewer);
                List<HomeLoan> homeLoans = new ArrayList<>();

                for(ActiveLoan loan : loans) {
                    homeLoans.add(new HomeLoan(loan, RepaymentRules.check(!loan.viewerIsLender(),
                            loan.lenderActive(), loan.repaymentWaiting())));
                }

                cache.store(viewer, lines);

                return new Home(new Net.Live(lines), Optional.of(queue), Optional.of(homeLoans));
            });

        } catch (DataAccessException | TransactionException e) {

            Net status = cache.lastKnown(viewer)
                    .<Net>map(Net.Cached::new)
                    .orElseGet(Net.Unavailable::new);

            return new Home(status, Optional.empty(), Optional.empty());             // CHANGED: was Optional.of(queue), Optional.of(homeLoans)

        }

    }
    public List<PersonLine> people (UUID viewer)  {

        Member actor = members.findById(viewer)
                .filter(Member::active)
                .orElseThrow(() -> new NotPermittedException(viewer, "Member is inactive"));
        List<PairBalance> pairBalances = queries.pairBalances(actor.id());
        List<PersonLine> personLines = new ArrayList<>();

        for(PairBalance pairBalance : pairBalances) {
            long balance = ViewerSide.balance(pairBalance.aNetMinor(), pairBalance.viewerIsMemberA());
            personLines.add(new PersonLine(pairBalance.otherId(),
                                pairBalance.otherName(), pairBalance.otherActive(), pairBalance.currency(), balance));
        }

        return personLines;

    }

    public PersonScreen person(UUID viewer, UUID otherId) {

        return snapshot.execute(status -> {                                          // ADDED: one snapshot

            Member actorViewer = members.findById(viewer)
                    .filter(Member::active)
                    .orElseThrow(() -> new NotPermittedException(viewer, "Member is inactive"));

            if(!queries.sharesApprovedRecord(actorViewer.id(), otherId))             // CHANGED: moved before anything about otherId is read
                throw new NotPermittedException(viewer, " has no record with " + otherId);

            Member actorOtherId = members.findById(otherId).orElseThrow();

            List<LedgerTransaction> transactions = queries.approvedRecordsBetween(viewer, otherId);
            List<LedgerTransaction> sortedWithCorrectionsTransactions = ViewerSide.placeCorrections(transactions);
            List<CurrencyGroup> groups = buildCurrencyGroups(viewer, sortedWithCorrectionsTransactions);

            boolean somethingLeftToSettle = groups.stream()                          // ADDED
                    .anyMatch(group -> group.balanceMinor() != 0);
            boolean cannotSettle = !actorOtherId.active() && somethingLeftToSettle;  // ADDED

            return new PersonScreen(otherId, actorOtherId.displayName(), actorOtherId.active(),
                    cannotSettle, groups);                                           // CHANGED: was true
        });

    }

    private List<CurrencyGroup> buildCurrencyGroups(UUID viewer, List<LedgerTransaction> transactions) {

        // CHANGED: a group for each currency the records have, in the order the query gives
        // them (by currency code), rather than for a fixed list of currencies
        Map<Currency, List<LedgerTransaction>> byCurrency = new LinkedHashMap<>();
        for (LedgerTransaction tx : transactions) {
            byCurrency.computeIfAbsent(tx.currency(), currency -> new ArrayList<>()).add(tx);
        }

        List<CurrencyGroup> groups = new ArrayList<>();
        for (Map.Entry<Currency, List<LedgerTransaction>> entry : byCurrency.entrySet()) {
            Currency currency = entry.getKey();
            List<LedgerTransaction> records = List.copyOf(entry.getValue());

            long signedBalanceMinor = 0L;
            for (LedgerTransaction tx : records) {
                if (tx.creditor().equals(viewer)) {
                    signedBalanceMinor = Math.addExact(signedBalanceMinor, tx.amountMinor());
                } else if (tx.debtor().equals(viewer)) {
                    signedBalanceMinor = Math.subtractExact(signedBalanceMinor, tx.amountMinor());
                }
            }

            groups.add(new CurrencyGroup(currency, signedBalanceMinor, records));
        }

        return List.copyOf(groups);

    }

}
