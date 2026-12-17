package com.yourname.lb.proxy;

import com.yourname.lb.backend.Backend;

import java.util.Optional;

/**
 * Picks the backend for a request. Stage 1 uses a single fixed backend; stage 2 replaces it
 * with "eligible backends from the pool + a pluggable strategy". The proxy only sees this
 * interface, so it never changes when selection logic does.
 */
@FunctionalInterface
public interface BackendSelector {

    /** @return the chosen backend, or empty if no backend can take the request (→ 503). */
    Optional<Backend> select(RequestContext ctx);

    static BackendSelector fixed(Backend backend) {
        Optional<Backend> only = Optional.of(backend);
        return ctx -> only;
    }
}
