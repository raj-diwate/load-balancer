package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.BackendPool;
import io.github.raj_diwate.lb.backend.SlowStart;
import io.github.raj_diwate.lb.strategy.LoadBalancingStrategy;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The real selector: eligible backends from the pool → strategy → slow start → circuit breaker.
 *
 * <ol>
 *   <li>Take the eligible backends (healthy, circuit not blocking) minus the excluded ones.</li>
 *   <li>Ask the strategy to pick one.</li>
 *   <li>If the pick is ramping up after recovery, keep it only with probability = ramp factor;
 *       otherwise drop it from the candidates and ask again.</li>
 *   <li>Reserve an in-flight slot ({@link Backend#tryAcquire()}); fails if the backend started
 *       draining since step 1.</li>
 *   <li>Claim circuit-breaker permission. A half-open backend may have run out of trial slots
 *       since step 1 (another thread took the last one); then drop it and ask again.</li>
 * </ol>
 * Each loop removes one candidate, so it ends after at most n rounds.
 *
 * <p>The strategy sits in a {@code volatile} field so it can be swapped at runtime (hot reload)
 * without locks: each request reads it once.
 */
public final class PoolBackendSelector implements BackendSelector {

    private final BackendPool pool;
    private final SlowStart slowStart;
    private volatile LoadBalancingStrategy strategy;

    public PoolBackendSelector(BackendPool pool, LoadBalancingStrategy strategy, SlowStart slowStart) {
        this.pool = Objects.requireNonNull(pool);
        this.strategy = Objects.requireNonNull(strategy);
        this.slowStart = Objects.requireNonNull(slowStart);
    }

    public PoolBackendSelector(BackendPool pool, LoadBalancingStrategy strategy) {
        this(pool, strategy, SlowStart.disabled());
    }

    @Override
    public Optional<Backend> select(RequestContext ctx, Set<Backend> excluded) {
        LoadBalancingStrategy s = strategy;
        List<Backend> candidates = pool.eligible();
        if (!excluded.isEmpty()) {
            candidates = new ArrayList<>(candidates);
            candidates.removeAll(excluded);
        }
        boolean copied = !excluded.isEmpty();

        boolean firstPick = true;
        while (!candidates.isEmpty()) {
            // Only the first pick goes through a stateful strategy (round robin's counter).
            // A second call would consume the next backend's turn: found in the stage 8 load test,
            // where traffic declined by a slow-starting b2 all went to b1 (65%) instead of
            // being split with b3 (26%). Later picks use a weighted random choice instead.
            Optional<Backend> pick = firstPick || !s.selectionHasSideEffects()
                    ? s.select(candidates, ctx)
                    : weightedRandom(candidates);
            firstPick = false;
            if (pick.isEmpty()) {
                return Optional.empty();
            }
            Backend b = pick.get();
            boolean skipForSlowStart = candidates.size() > 1 && s.supportsSlowStart() && slowStart.shouldSkip(b);
            if (!skipForSlowStart && b.tryAcquire()) {
                if (b.breaker().tryAcquirePermission()) {
                    return pick; // caller now owns one in-flight slot and must release it
                }
                b.release();
            }
            if (!copied) {
                candidates = new ArrayList<>(candidates); // pool snapshots are immutable
                copied = true;
            }
            candidates.remove(b);
        }
        return Optional.empty();
    }

    private static Optional<Backend> weightedRandom(List<Backend> candidates) {
        int total = 0;
        for (Backend b : candidates) {
            total += b.effectiveWeight();
        }
        int r = java.util.concurrent.ThreadLocalRandom.current().nextInt(total);
        for (Backend b : candidates) {
            r -= b.effectiveWeight();
            if (r < 0) {
                return Optional.of(b);
            }
        }
        return Optional.of(candidates.get(candidates.size() - 1));
    }

    public LoadBalancingStrategy strategy() {
        return strategy;
    }

    public void setStrategy(LoadBalancingStrategy strategy) {
        this.strategy = Objects.requireNonNull(strategy);
    }
}
