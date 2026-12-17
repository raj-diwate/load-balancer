package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.backend.Backend;

import java.util.Optional;
import java.util.Set;

/**
 * Picks the backend for a request. The proxy only sees this interface, so it never changes when
 * selection logic does.
 *
 * <p>A successful selection has already reserved an in-flight slot ({@code Backend.tryAcquire})
 * and claimed circuit-breaker permission on the returned backend. The caller must release the
 * slot exactly once and report the outcome (via {@code PassiveHealthTracker}).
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
}
