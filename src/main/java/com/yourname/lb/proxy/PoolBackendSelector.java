package com.yourname.lb.proxy;

import com.yourname.lb.backend.Backend;
import com.yourname.lb.backend.BackendPool;
import com.yourname.lb.strategy.LoadBalancingStrategy;

import java.util.Objects;
import java.util.Optional;

/**
 * The real selector: "eligible backends from the pool" + "the configured strategy".
 *
 * <p>The strategy sits in a {@code volatile} field so it can be swapped at runtime (hot reload
 * in stage 6) without locks: each request reads the field once and uses whatever strategy was
 * current at that moment. A request never sees half of one strategy and half of another.
 */
public final class PoolBackendSelector implements BackendSelector {

    private final BackendPool pool;
    private volatile LoadBalancingStrategy strategy;

    public PoolBackendSelector(BackendPool pool, LoadBalancingStrategy strategy) {
        this.pool = Objects.requireNonNull(pool);
        this.strategy = Objects.requireNonNull(strategy);
    }

    @Override
    public Optional<Backend> select(RequestContext ctx) {
        return strategy.select(pool.eligible(), ctx);
    }

    public LoadBalancingStrategy strategy() {
        return strategy;
    }

    public void setStrategy(LoadBalancingStrategy strategy) {
        this.strategy = Objects.requireNonNull(strategy);
    }
}
