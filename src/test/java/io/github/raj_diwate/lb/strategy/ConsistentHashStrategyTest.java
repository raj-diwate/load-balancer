package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.github.raj_diwate.lb.strategy.Fixtures.backend;
import static io.github.raj_diwate.lb.strategy.Fixtures.backends;
import static io.github.raj_diwate.lb.strategy.Fixtures.fromIp;
import static org.assertj.core.api.Assertions.assertThat;

class ConsistentHashStrategyTest {

    private static final int KEYS = 20_000;

    private static String ip(int i) {
        return "10." + (i >> 16 & 255) + "." + (i >> 8 & 255) + "." + (i & 255);
    }

    /** Which backend each of KEYS client IPs maps to. */
    private static Map<String, String> assignment(ConsistentHashStrategy s, List<Backend> list) {
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < KEYS; i++) {
            out.put(ip(i), s.select(list, fromIp(ip(i))).orElseThrow().id());
        }
        return out;
    }

    private static Map<String, Integer> shares(Map<String, String> assignment) {
        Map<String, Integer> counts = new HashMap<>();
        assignment.values().forEach(id -> counts.merge(id, 1, Integer::sum));
        return counts;
    }

    @Test
    void sameClientAlwaysGetsSameBackend() {
        ConsistentHashStrategy ch = new ConsistentHashStrategy();
        List<Backend> list = backends(5);
        Backend first = ch.select(list, fromIp("192.168.1.77")).orElseThrow();
        for (int i = 0; i < 100; i++) {
            assertThat(ch.select(list, fromIp("192.168.1.77"))).hasValue(first);
        }
    }

    @Test
    void spreadsKeysRoughlyEvenly() {
        Map<String, Integer> counts = shares(assignment(new ConsistentHashStrategy(), backends(4)));
        // Ideal 25% each. With 100 virtual nodes the spread stays within a few percent.
        assertThat(counts.values()).allSatisfy(n -> assertThat(n).isBetween(KEYS * 20 / 100, KEYS * 30 / 100));
    }

    @Test
    void removingABackendOnlyMovesItsOwnKeys() {
        ConsistentHashStrategy ch = new ConsistentHashStrategy();
        List<Backend> four = backends(4);
        Map<String, String> before = assignment(ch, four);

        List<Backend> three = new ArrayList<>(four);
        three.removeIf(b -> b.id().equals("b3")); // b3 became unhealthy
        Map<String, String> after = assignment(ch, three);

        for (String key : before.keySet()) {
            if (!before.get(key).equals("b3")) {
                assertThat(after.get(key)).as("key %s should not move", key).isEqualTo(before.get(key));
            }
        }
        // And when b3 recovers, its clients come back to it.
        assertThat(assignment(ch, four)).isEqualTo(before);
    }

    @Test
    void addingABackendMovesAboutOneNth() {
        ConsistentHashStrategy ch = new ConsistentHashStrategy();
        Map<String, String> before = assignment(ch, backends(4));
        Map<String, String> after = assignment(ch, backends(5));

        long moved = before.keySet().stream().filter(k -> !before.get(k).equals(after.get(k))).count();
        // Ideal: 1/5 = 20%. hash % n would move ~80%.
        assertThat(moved).isBetween((long) KEYS * 12 / 100, (long) KEYS * 28 / 100);
        // Everything that moved, moved to the new backend.
        before.keySet().stream().filter(k -> !before.get(k).equals(after.get(k)))
                .forEach(k -> assertThat(after.get(k)).isEqualTo("b5"));
    }

    @Test
    void weightsGiveProportionalShares() {
        List<Backend> list = List.of(backend("heavy", 3), backend("light", 1));
        Map<String, Integer> counts = shares(assignment(new ConsistentHashStrategy(), list));

        double heavyShare = counts.get("heavy") / (double) KEYS;
        assertThat(heavyShare).isBetween(0.68, 0.82); // ideal 0.75
    }

    @Test
    void mappingDoesNotDependOnCandidateOrder() {
        ConsistentHashStrategy ch = new ConsistentHashStrategy();
        List<Backend> list = backends(4);
        List<Backend> reversed = new ArrayList<>(list);
        java.util.Collections.reverse(reversed);

        assertThat(assignment(ch, reversed)).isEqualTo(assignment(ch, list));
    }

    @Test
    void hashIsDeterministic() {
        assertThat(ConsistentHashStrategy.hash("10.0.0.1")).isEqualTo(ConsistentHashStrategy.hash("10.0.0.1"));
        assertThat(ConsistentHashStrategy.hash("10.0.0.1")).isNotEqualTo(ConsistentHashStrategy.hash("10.0.0.2"));
    }
}
