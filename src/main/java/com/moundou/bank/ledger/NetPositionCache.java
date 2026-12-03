package com.moundou.bank.ledger;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component                                  // ADDED: Spring makes the one cache DashboardService needs
public class NetPositionCache {

    private final ConcurrentHashMap<UUID, List<NetLine>> cache = new ConcurrentHashMap<>();

    public void store(UUID member, List<NetLine>  lines) {
        if (member != null && lines != null)
            cache.put(member, List.copyOf(lines));
    }
    public Optional<List<NetLine>> lastKnown(UUID memberId) {
        return Optional.ofNullable(cache.get(memberId));
    }

}
