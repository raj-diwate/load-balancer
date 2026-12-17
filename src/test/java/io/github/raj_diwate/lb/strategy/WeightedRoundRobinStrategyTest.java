package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.raj_diwate.lb.strategy.Fixtures.backend;
import static io.github.raj_diwate.lb.strategy.Fixtures.pickCounts;
import static io.github.raj_diwate.lb.strategy.Fixtures.request;
import static org.assertj.core.api.Assertions.assertThat;

class WeightedRoundRobinStrategyTest {

    @Test
    void smoothSequenceMatchesNginx() {
        List<Backend> list = List.of(backend("a", 5), backend("b", 1), backend("c", 1));
        WeightedRoundRobinStrategy wrr = new WeightedRoundRobinStrategy();

        List<String> picks = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            picks.add(wrr.select(list, request()).orElseThrow().id());
        }

        // Not a,a,a,a,a,b,c: the heavy backend's turns are interleaved with the others.
        assertThat(picks).containsExactly("a", "a", "b", "a", "c", "a", "a");
    }

    @Test
    void everyWindowOfTotalWeightHonoursWeightsExactly() {
        List<Backend> list = List.of(backend("a", 3), backend("b", 2), backend("c", 1));
        WeightedRoundRobinStrategy wrr = new WeightedRoundRobinStrategy();

        for (int window = 0; window < 50; window++) {
            Map<String, Integer> counts = pickCounts(wrr, list, 6);
            assertThat(counts).containsEntry("a", 3).containsEntry("b", 2).containsEntry("c", 1);
        }
    }

    @Test
    void equalWeightsBehaveLikeRoundRobin() {
        List<Backend> list = List.of(backend("a"), backend("b"), backend("c"));
        assertThat(pickCounts(new WeightedRoundRobinStrategy(), list, 300))
                .containsEntry("a", 100).containsEntry("b", 100).containsEntry("c", 100);
    }

    @Test
    void picksUpWeightChangesAtRuntime() {
        Backend a = backend("a", 1);
        Backend b = backend("b", 1);
        List<Backend> list = List.of(a, b);
        WeightedRoundRobinStrategy wrr = new WeightedRoundRobinStrategy();
        pickCounts(wrr, list, 5);

        b.setWeight(4);

        assertThat(pickCounts(wrr, list, 50)).containsEntry("a", 10).containsEntry("b", 40);
    }

    @Test
    void keepsExactProportionsUnderConcurrency() throws Exception {
        List<Backend> list = List.of(backend("a", 5), backend("b", 2), backend("c", 1));
        WeightedRoundRobinStrategy wrr = new WeightedRoundRobinStrategy();
        Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        int threads = 32;
        int perThread = 8 * 1000; // total is a multiple of totalWeight (8)

        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        counts.computeIfAbsent(wrr.select(list, request()).orElseThrow().id(),
                                k -> new AtomicInteger()).incrementAndGet();
                    }
                });
            }
        }

        int windows = threads * perThread / 8;
        assertThat(counts.get("a").get()).isEqualTo(5 * windows);
        assertThat(counts.get("b").get()).isEqualTo(2 * windows);
        assertThat(counts.get("c").get()).isEqualTo(windows);
    }
}
