package com.yourname.lb.proxy;

import com.yourname.lb.backend.Backend;

import java.util.Optional;
import java.util.Set;

/**
 * Picks the backend for a request. The proxy only sees this interface, so it never changes when
 * selection logic does.
 *
 * <p>A successful selection has already claimed circuit-breaker permission on the returned
 * backend; the caller must report the outcome to it (via {@code PassiveHealthTracker}).
 */
@FunctionalInterface
public interface BackendSelector {

    /**
     * @param excluded backends not to use (already tried by this request, for retries)
     * @return the chosen backend, or empty if no backend can take the request (→ 503)
     */
    Optional<Backend> select(RequestContext ctx, Set<Backend> excluded);

    default Optional<Backend> select(RequestContext ctx) {
        return select(ctx, Set.of());
    }

    static BackendSelector fixed(Backend backend) {
        Optional<Backend> only = Optional.of(backend);
        return (ctx, excluded) -> excluded.contains(backend) ? Optional.empty() : only;
    }
}
