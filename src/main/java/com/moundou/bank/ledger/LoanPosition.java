package com.moundou.bank.ledger;

public record LoanPosition(long amountMinor, long paidMinor, long waitingMinor) {

    public LoanPosition {
        if(amountMinor <= 0 || paidMinor < 0 || waitingMinor < 0 || paidMinor > amountMinor
                                                                            || waitingMinor > (amountMinor - paidMinor))
            throw new IllegalArgumentException();
    }

    public long owedMinor() { return amountMinor - paidMinor; }
    public long freeToPayMinor() { return owedMinor() - waitingMinor; }
    public boolean settled() { return owedMinor() == 0; }
    public boolean allows(long repaymentMinor) { return repaymentMinor <= freeToPayMinor() && repaymentMinor > 0; }

}
