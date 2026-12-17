package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Pick two backends at random, send to the less loaded one.
 *
 * <p>Why not always pick the globally least loaded? With several load balancers (or stale load
 * data), all of them see the same "least loaded" server and stampede it. Two random choices
 * avoid the herd while still steering away from busy servers. Mathematically, the maximum load
 * drops from about log n / log log n (pure random) to about log log n. Envoy and Finagle use this.
 *
 * <p>Cost is O(1), independent of the number of backends.
 */
public final class PowerOfTwoChoicesStrategy implements LoadBalancingStrategy {

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        int n = candidates.size();
        if (n == 0) {
            return Optional.empty();
        }
        if (n == 1) {
            return Optional.of(candidates.get(0));
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int i = random.nextInt(n);
        int j = random.nextInt(n - 1);
        if (j >= i) {
            j++; // two distinct indexes, uniformly
        }
        Backend a = candidates.get(i);
        Backend b = candidates.get(j);
        long loadA = (long) a.activeRequests() * b.effectiveWeight();
        long loadB = (long) b.activeRequests() * a.effectiveWeight();
        if (loadA == loadB) {
            return Optional.of(random.nextBoolean() ? a : b);
        }
        return Optional.of(loadA < loadB ? a : b);
    }

    @Override
    public String name() {
        return "p2c";
    }
}
