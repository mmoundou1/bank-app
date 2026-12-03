package com.moundou.bank.ledger;

import com.moundou.bank.NotPermittedException;
import com.moundou.bank.identity.Member;
import com.moundou.bank.identity.MemberDirectory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

@Service
public class DashboardService {

    private final BalanceQueries queries;
    private final DualConfirmationService dualConfirmationService;
    private final MemberDirectory members;
    private final NetPositionCache cache;
    private final PlatformTransactionManager transactionManager;
    private static final List<Currency> SUPPORTED_CURRENCIES = List.of(
            Currency.getInstance("EUR"),
            Currency.getInstance("USD"),
            Currency.getInstance("XAF")
    );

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
        this.transactionManager = transactionManager;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public Home home(UUID viewer) {

        Member actor = members.findById(viewer)
                .filter(Member::active)
                .orElseThrow(() -> new NotPermittedException(viewer, "Member is inactive"));

        DualConfirmationService.TransactionQueue queue = dualConfirmationService.queue(actor.id());
        List<ActiveLoan> loans = queries.activeLoans(actor.id());
        List<HomeLoan> homeLoans = new ArrayList<>();

        for(ActiveLoan loan : loans) {
            homeLoans.add(new HomeLoan(loan, RepaymentRules.check(!loan.viewerIsLender(),
                    loan.lenderActive(), loan.repaymentWaiting())));
        }

        try {

            List<NetLine> lines = queries.netPositions(actor.id());
            Net status = new Net.Live(lines);

            cache.store(actor.id(), lines);

            return new Home(status, Optional.of(queue), Optional.of(homeLoans));

        } catch (DataAccessException | TransactionException e) {

            Net status = cache.lastKnown(actor.id())
                    .<Net>map(Net.Cached::new)
                    .orElseGet(Net.Unavailable::new);

            return new Home(status, Optional.of(queue), Optional.of(homeLoans));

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

        Member actorViewer = members.findById(viewer)
                .filter(Member::active)
                .orElseThrow(() -> new NotPermittedException(viewer, "Member is inactive"));
        Member actorOtherId = members.findById(otherId).orElseThrow();
        boolean active = members.findById(otherId).orElseThrow().active();

        if(!queries.sharesApprovedRecord(viewer, otherId))
            throw new NotPermittedException(viewer, " has no record with " + otherId);

        List<LedgerTransaction> transactions = queries.approvedRecordsBetween(viewer, otherId);
        List<LedgerTransaction> sortedWithCorrectionsTransactions = ViewerSide.placeCorrections(transactions);
        List<CurrencyGroup> groups = buildCurrencyGroups(viewer, sortedWithCorrectionsTransactions);

        return new PersonScreen(otherId, actorOtherId.displayName(), actorOtherId.active(), true, groups);

    }

    private List<CurrencyGroup> buildCurrencyGroups(UUID viewer, List<LedgerTransaction> transactions) {

        Map<Currency, List<LedgerTransaction>> byCurrency = new LinkedHashMap<>();
        for (Currency currency : SUPPORTED_CURRENCIES) {
            byCurrency.put(currency, new ArrayList<>());
        }

        for (LedgerTransaction tx : transactions) {
            List<LedgerTransaction> bucket = byCurrency.get(tx.currency());
            if (bucket != null) {
                bucket.add(tx);
            }
        }

        List<CurrencyGroup> groups = new ArrayList<>();
        for (Map.Entry<Currency, List<LedgerTransaction>> entry : byCurrency.entrySet()) {
            if (entry.getValue().isEmpty()) {
                continue;
            }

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
