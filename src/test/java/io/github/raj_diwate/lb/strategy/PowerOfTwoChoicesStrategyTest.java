package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.github.raj_diwate.lb.strategy.Fixtures.backend;
import static io.github.raj_diwate.lb.strategy.Fixtures.backends;
import static io.github.raj_diwate.lb.strategy.Fixtures.load;
import static io.github.raj_diwate.lb.strategy.Fixtures.pickCounts;
import static io.github.raj_diwate.lb.strategy.Fixtures.request;
import static org.assertj.core.api.Assertions.assertThat;

class PowerOfTwoChoicesStrategyTest {

    private final PowerOfTwoChoicesStrategy p2c = new PowerOfTwoChoicesStrategy();

    @Test
    void neverPicksTheMostLoadedBackend() {
        Backend busy = backend("busy");
        load(busy, 10);
        List<Backend> list = List.of(busy, backend("x"), backend("y"));

        // Whatever pair is drawn, the busy one loses the comparison.
        assertThat(pickCounts(p2c, list, 5_000)).doesNotContainKey("busy");
    }

    @Test
    void spreadsEvenlyWhenIdle() {
        Map<String, Integer> counts = pickCounts(p2c, backends(4), 8_000);
        assertThat(counts.values()).allSatisfy(n -> assertThat(n).isBetween(1_600, 2_400));
    }

    @Test
    void singleAndEmptyCandidates() {
        Backend only = backend("only");
        assertThat(p2c.select(List.of(only), request())).hasValue(only);
        assertThat(p2c.select(List.of(), request())).isEmpty();
    }
}
