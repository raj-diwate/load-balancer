package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.github.raj_diwate.lb.strategy.Fixtures.backend;
import static io.github.raj_diwate.lb.strategy.Fixtures.load;
import static io.github.raj_diwate.lb.strategy.Fixtures.pickCounts;
import static io.github.raj_diwate.lb.strategy.Fixtures.request;
import static org.assertj.core.api.Assertions.assertThat;

class LeastConnectionsStrategyTest {

    private final LeastConnectionsStrategy lc = new LeastConnectionsStrategy();

    @Test
    void picksBackendWithFewestActiveRequests() {
        Backend a = backend("a");
        Backend b = backend("b");
        Backend c = backend("c");
        load(a, 5);
        load(b, 1);
        load(c, 3);

        assertThat(lc.select(List.of(a, b, c), request())).hasValue(b);
    }

    @Test
    void weightScalesCapacity() {
        Backend small = backend("small", 1);
        Backend big = backend("big", 4);
        load(small, 2);  // 2 / 1 = 2.0
        load(big, 6);    // 6 / 4 = 1.5  → less loaded relative to capacity

        assertThat(lc.select(List.of(small, big), request())).hasValue(big);
    }

    @Test
    void tiesAreSpreadRandomlyNotAlwaysFirst() {
        List<Backend> idle = List.of(backend("a"), backend("b"), backend("c"));

        Map<String, Integer> counts = pickCounts(lc, idle, 9_000);

        // Expected ~3000 each; allow generous slack for randomness.
        assertThat(counts.values()).allSatisfy(n -> assertThat(n).isBetween(2_500, 3_500));
    }

    @Test
    void followsLoadAsRequestsFinish() {
        Backend a = backend("a");
        Backend b = backend("b");
        load(a, 2);
        assertThat(lc.select(List.of(a, b), request())).hasValue(b);

        a.release();
        a.release();
        load(b, 1);
        assertThat(lc.select(List.of(a, b), request())).hasValue(a);
    }

    @Test
    void emptyCandidatesGiveEmpty() {
        assertThat(lc.select(List.of(), request())).isEmpty();
    }
}
