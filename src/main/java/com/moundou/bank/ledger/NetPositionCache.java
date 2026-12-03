package com.moundou.bank.ledger;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public class NetPositionCache {
    public void store(UUID member, List<NetLine>  lines) {}
    public Optional<List<NetLine>> lastKnown(UUID memberId) {
        return null;
    }
}
