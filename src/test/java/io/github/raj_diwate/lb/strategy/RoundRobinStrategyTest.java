package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.raj_diwate.lb.strategy.Fixtures.backends;
import static io.github.raj_diwate.lb.strategy.Fixtures.request;
import static org.assertj.core.api.Assertions.assertThat;

class RoundRobinStrategyTest {

    @Test
    void cyclesThroughBackendsInOrder() {
        List<Backend> list = backends(3);
        RoundRobinStrategy rr = new RoundRobinStrategy();

        List<String> picks = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            picks.add(rr.select(list, request()).orElseThrow().id());
        }

        assertThat(picks).containsExactly("b1", "b2", "b3", "b1", "b2", "b3", "b1");
    }

    @Test
    void emptyCandidatesGiveEmpty() {
        assertThat(new RoundRobinStrategy().select(List.of(), request())).isEmpty();
    }

    @Test
    void survivesIntegerOverflow() {
        List<Backend> list = backends(3);
        RoundRobinStrategy rr = new RoundRobinStrategy(Integer.MAX_VALUE - 2);

        // Counter passes MAX_VALUE and wraps negative; floorMod must keep indexes valid.
        for (int i = 0; i < 10; i++) {
            assertThat(rr.select(list, request())).isPresent();
        }
    }

    @Test
    void adaptsWhenCandidateListShrinks() {
        RoundRobinStrategy rr = new RoundRobinStrategy();
        List<Backend> three = backends(3);
        rr.select(three, request());
        rr.select(three, request());

        List<Backend> one = List.of(three.get(0));
        assertThat(rr.select(one, request())).hasValue(three.get(0));
    }

    /** 64 threads hammering one strategy: every backend gets exactly the same number of picks. */
    @Test
    void isExactlyFairUnderConcurrency() throws Exception {
        List<Backend> list = backends(4);
        RoundRobinStrategy rr = new RoundRobinStrategy();
        int threads = 64;
        int perThread = 10_000;
        Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        CountDownLatch go = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < perThread; i++) {
                        String id = rr.select(list, request()).orElseThrow().id();
                        counts.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
                    }
                    return null;
                });
            }
            go.countDown(); // start all threads at once for maximum contention
        }

        int expected = threads * perThread / 4;
        assertThat(counts.values()).extracting(AtomicInteger::get).containsOnly(expected);
    }
}
