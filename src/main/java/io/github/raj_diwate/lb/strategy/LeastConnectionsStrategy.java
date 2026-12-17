package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Sends the request to the backend with the fewest in-flight requests relative to its weight.
 *
 * <p>Round robin assumes every request costs the same. When some requests are slow (a report
 * that takes 2 s next to a lookup that takes 5 ms), slow requests pile up on whichever backend
 * got them. Least connections notices the pile-up and routes around it.
 *
 * <p>Score = active / weight, compared without division ({@code a1*w2 < a2*w1}) to stay exact.
 * Ties are broken at random (reservoir sampling), otherwise at low load the first backend in
 * the list would get every request.
 *
 * <p>Thread safety: no shared state of its own; it only reads each backend's
 * {@code AtomicInteger}. Two threads may read the same counts at the same moment and both pick
 * the same backend; that small race is accepted by every real load balancer, since locking all
 * selection would cost far more than the occasional extra request on one server.
 */
public final class LeastConnectionsStrategy implements LoadBalancingStrategy {

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        Backend best = null;
        long bestActive = 0;
        long bestWeight = 1;
        int ties = 0;
        for (Backend b : candidates) {
            long active = b.activeRequests();
            long weight = b.effectiveWeight();
            if (best == null) {
                best = b;
                bestActive = active;
                bestWeight = weight;
                ties = 1;
                continue;
            }
            long cmp = active * bestWeight - bestActive * weight; // <0 means b is less loaded
            if (cmp < 0) {
                best = b;
                bestActive = active;
                bestWeight = weight;
                ties = 1;
            } else if (cmp == 0 && random.nextInt(++ties) == 0) {
                best = b; // each tied backend ends up chosen with equal probability
                bestActive = active;
                bestWeight = weight;
            }
        }
        return Optional.of(best);
    }

    @Override
    public String name() {
        return "least-connections";
    }
}
