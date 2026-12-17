package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.BackendPool;
import io.github.raj_diwate.lb.backend.SlowStart;
import io.github.raj_diwate.lb.health.CircuitBreakerSettings;
import io.github.raj_diwate.lb.strategy.ConsistentHashStrategy;
import io.github.raj_diwate.lb.strategy.LeastConnectionsStrategy;
import io.github.raj_diwate.lb.strategy.RoundRobinStrategy;
import io.github.raj_diwate.lb.testutil.FakeTicker;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PoolBackendSelectorTest {

    private final FakeTicker clock = new FakeTicker();
    // circuit opens after 1 failure, 10 s open, 1 trial
    private final CircuitBreakerSettings cbSettings = new CircuitBreakerSettings(1, Duration.ofSeconds(10), 1, 1);
    private final Backend a = backend("a");
    private final Backend b = backend("b");
    private final Backend c = backend("c");
    private final BackendPool pool = new BackendPool(List.of(a, b, c));
    private final RequestContext ctx = new RequestContext("r", "10.0.0.1", "http", null, "GET", "/", null, Map.of(), null, 0L);

    private Backend backend(String id) {
        return new Backend(id, URI.create("http://" + id + ":1"), 1, cbSettings, clock);
    }

    private static void markDown(Backend x) {
        for (int i = 0; i < 3; i++) {
            x.health().record(false, "down", 3, 2);
        }
    }

    private Map<String, Integer> counts(PoolBackendSelector s, int n) {
        Map<String, Integer> out = new HashMap<>();
        for (int i = 0; i < n; i++) {
            s.select(ctx).ifPresent(x -> {
                out.merge(x.id(), 1, Integer::sum);
                x.release(); // selection reserved an in-flight slot; the request "finished"
            });
        }
        return out;
    }

    @Test
    void skipsUnhealthyBackends() {
        markDown(b);
        PoolBackendSelector s = new PoolBackendSelector(pool, new RoundRobinStrategy());

        assertThat(counts(s, 100)).containsOnlyKeys("a", "c");
    }

    @Test
    void skipsBackendsWithOpenCircuit() {
        a.breaker().onFailure(); // opens
        PoolBackendSelector s = new PoolBackendSelector(pool, new RoundRobinStrategy());

        assertThat(counts(s, 100)).containsOnlyKeys("b", "c");
    }

    @Test
    void respectsExcludedSet() {
        PoolBackendSelector s = new PoolBackendSelector(pool, new RoundRobinStrategy());
        for (int i = 0; i < 20; i++) {
            assertThat(s.select(ctx, Set.of(a, b))).hasValue(c);
        }
    }

    @Test
    void emptyWhenNothingIsEligible() {
        markDown(a);
        markDown(b);
        markDown(c);
        assertThat(new PoolBackendSelector(pool, new RoundRobinStrategy()).select(ctx)).isEmpty();
    }

    @Test
    void halfOpenBackendGetsOnlyItsTrialRequests() {
        a.breaker().onFailure();
        clock.advance(Duration.ofSeconds(10)); // a may now take 1 trial
        PoolBackendSelector s = new PoolBackendSelector(pool, new RoundRobinStrategy());

        Map<String, Integer> picks = counts(s, 30);

        assertThat(picks.get("a")).isEqualTo(1); // exactly one trial, the rest go elsewhere
        assertThat(picks.get("b") + picks.get("c")).isEqualTo(29);
    }

    /**
     * Least connections + a freshly recovered backend with 0 active requests would normally send
     * it everything. Slow start caps it near its ramp factor instead.
     */
    @Test
    void slowStartLimitsTrafficToRecoveredBackend() {
        a.acquire();
        b.acquire(); // a and b busy, c idle → least-connections always wants c
        c.markRecovered(); // ...but c just recovered: factor 0.1
        PoolBackendSelector s = new PoolBackendSelector(pool, new LeastConnectionsStrategy(),
                new SlowStart(Duration.ofSeconds(30), clock));

        int toC = counts(s, 10_000).getOrDefault("c", 0);
        assertThat(toC).isBetween(800, 1_200); // ~10%, not 100%

        clock.advance(Duration.ofSeconds(30)); // ramp complete
        assertThat(counts(s, 1_000)).containsOnlyKeys("c");
    }

    /**
     * Found by the stage 8 load test: when slow start turned down b's pick, round robin was asked
     * again, which consumed the next counter value; c's turn went to a, so a got ~65% and c ~26%.
     * The traffic b declines must be split evenly between the others.
     */
    @Test
    void trafficTurnedDownBySlowStartIsSplitFairly() {
        b.markRecovered(); // b ramping up at factor 0.1
        PoolBackendSelector s = new PoolBackendSelector(pool, new RoundRobinStrategy(),
                new SlowStart(Duration.ofSeconds(30), clock));

        Map<String, Integer> picks = counts(s, 30_000);

        assertThat(picks.get("b")).isBetween(700, 1_300);                     // ~10% of its 1/3
        double ratio = picks.get("a") / (double) picks.get("c");
        assertThat(ratio).as("a/c ratio, a=%d c=%d", picks.get("a"), picks.get("c")).isBetween(0.95, 1.05);
    }

    @Test
    void slowStartDoesNotBreakConsistentHashAffinity() {
        PoolBackendSelector s = new PoolBackendSelector(pool, new ConsistentHashStrategy(),
                new SlowStart(Duration.ofSeconds(30), clock));
        Backend home = s.select(ctx).orElseThrow();
        home.markRecovered();

        assertThat(counts(s, 200)).containsOnlyKeys(home.id());
    }
}
