package io.github.raj_diwate.lb.sticky;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.BackendPool;
import io.github.raj_diwate.lb.proxy.BackendSelector;
import io.github.raj_diwate.lb.proxy.RequestContext;

import java.util.Optional;
import java.util.Set;

/**
 * Decorator: honour the sticky cookie if the pinned backend can take the request, otherwise
 * fall back to the normal selector. Wrapping instead of changing PoolBackendSelector keeps
 * stickiness entirely optional and separately testable.
 *
 * <p>A pinned pick skips the strategy and slow start on purpose: affinity is the point.
 */
public final class StickyBackendSelector implements BackendSelector {

    private final BackendSelector delegate;
    private final BackendPool pool;
    private final StickySessions sticky;

    public StickyBackendSelector(BackendSelector delegate, BackendPool pool, StickySessions sticky) {
        this.delegate = delegate;
        this.pool = pool;
        this.sticky = sticky;
    }

    @Override
    public Optional<Backend> select(RequestContext ctx, Set<Backend> excluded) {
        Optional<Backend> pinned = sticky.pinnedBackendId(ctx).flatMap(pool::find)
                .filter(b -> !excluded.contains(b) && b.isEligible());
        if (pinned.isPresent()) {
            Backend b = pinned.get();
            if (b.tryAcquire()) {
                if (b.breaker().tryAcquirePermission()) {
                    return pinned;
                }
                b.release();
            }
        }
        return delegate.select(ctx, excluded);
    }
}
