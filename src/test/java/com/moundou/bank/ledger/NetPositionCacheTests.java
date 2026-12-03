package com.moundou.bank.ledger;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fast suite. The last net lines Home showed each member, kept for degraded mode
 * (Dashboard 7.6, D1 and D2; 8.5). This is the specification for NetPositionCache:
 * when every test passes, the cache is right.
 *
 *   store(member, lines)   after each successful Home load
 *   lastKnown(member)      Optional.empty() = nothing cached (D2);
 *                          Optional.of(List.of()) = cached, no lines (D1b)
 */
class NetPositionCacheTests {

    static final UUID AMA = UUID.randomUUID();
    static final UUID BEN = UUID.randomUUID();
    static final Currency USD = Currency.getInstance("USD");
    static final Currency EUR = Currency.getInstance("EUR");

    final NetPositionCache cache = new NetPositionCache();

    @Test
    void aNewCacheHoldsNothing() {                                                 // NC1, D2 after a restart
        assertThat(cache.lastKnown(AMA)).isEmpty();
    }

    @Test
    void whatIsStoredComesBack() {                                                 // NC2, D1
        List<NetLine> lines = List.of(new NetLine(EUR, -1_500), new NetLine(USD, 3_000));

        cache.store(AMA, lines);

        assertThat(cache.lastKnown(AMA)).contains(lines);
    }

    @Test
    void aLaterLoadReplacesTheEarlierOne() {                                       // NC3
        cache.store(AMA, List.of(new NetLine(USD, 3_000)));
        cache.store(AMA, List.of(new NetLine(USD, 1_000), new NetLine(EUR, 500)));

        assertThat(cache.lastKnown(AMA)).contains(List.of(new NetLine(USD, 1_000), new NetLine(EUR, 500)));
    }

    @Test
    void oneMembersLinesAreNeverAnothers() {                                       // NC4, SEC-2
        cache.store(AMA, List.of(new NetLine(USD, 3_000)));

        assertThat(cache.lastKnown(BEN)).isEmpty();
    }

    @Test
    void changingTheListAfterwardsDoesNotChangeTheCache() {                        // NC5
        List<NetLine> lines = new ArrayList<>(List.of(new NetLine(USD, 3_000)));
        cache.store(AMA, lines);

        lines.add(new NetLine(EUR, 999));
        lines.set(0, new NetLine(USD, 0));

        assertThat(cache.lastKnown(AMA)).contains(List.of(new NetLine(USD, 3_000)));
    }

    @Test
    void anEmptyListIsCachedNotMissing() {                                         // NC6, D1b, decided 2026-12-01
        cache.store(AMA, List.of());

        Optional<List<NetLine>> known = cache.lastKnown(AMA);

        assertThat(known).isPresent();
        assertThat(known.get()).isEmpty();
    }

    @Test
    void manyMembersStoredAtOnceAreAllKept() throws Exception {                    // NC7
        // Requests run on several threads at once. A plain HashMap loses entries when
        // two threads add at the same moment, most often while it grows; 16 threads
        // adding 20,000 members between them make that show up on every run.
        int threads = 16;
        int perThread = 1_250;
        List<List<UUID>> ids = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            List<UUID> slice = new ArrayList<>();
            for (int i = 0; i < perThread; i++) {
                slice.add(UUID.randomUUID());
            }
            ids.add(slice);
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (List<UUID> slice : ids) {
                pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < slice.size(); i++) {
                        cache.store(slice.get(i), List.of(new NetLine(USD, i)));
                    }
                    return null;
                });
            }
            start.countDown();
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }

        for (List<UUID> slice : ids) {
            for (int i = 0; i < slice.size(); i++) {
                assertThat(cache.lastKnown(slice.get(i))).contains(List.of(new NetLine(USD, i)));
            }
        }
    }
}