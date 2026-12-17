package io.github.raj_diwate.lb.backend;

import java.net.URI;

/**
 * What the configuration says about a backend: identity and weight, no runtime state.
 * The load balancer turns specs into live {@link Backend} objects.
 */
public record BackendSpec(String id, URI url, int weight) {

    public BackendSpec {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("backend id is required");
        }
    }

    public static BackendSpec of(String id, String url) {
        return new BackendSpec(id, URI.create(url), 1);
    }
}
