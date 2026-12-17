package com.yourname.lb.backend;

import java.net.URI;
import java.util.Objects;

/**
 * One upstream server the load balancer can send traffic to.
 *
 * <p>Stage 1 only needs an id and a base URL. Later stages add weight, active-request count,
 * health state, circuit breaker and draining flag to this class.
 */
public final class Backend {

    private final String id;
    private final URI baseUri;

    public Backend(String id, URI baseUri) {
        this.id = Objects.requireNonNull(id, "id");
        this.baseUri = normalize(Objects.requireNonNull(baseUri, "baseUri"));
    }

    public String id() {
        return id;
    }

    public URI baseUri() {
        return baseUri;
    }

    /** Full target URI for a request path such as "/api/items?x=1". */
    public URI resolve(String pathAndQuery) {
        String base = baseUri.toString();
        return URI.create(base + (pathAndQuery.startsWith("/") ? pathAndQuery : "/" + pathAndQuery));
    }

    /** Drop a trailing slash so "http://h:1/" + "/x" never becomes "http://h:1//x". */
    private static URI normalize(URI uri) {
        String s = uri.toString();
        if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) {
            throw new IllegalArgumentException("Backend URL must be http or https: " + uri);
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("Backend URL has no host: " + uri);
        }
        return URI.create(s.endsWith("/") ? s.substring(0, s.length() - 1) : s);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Backend b && b.id.equals(id);
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }

    @Override
    public String toString() {
        return id + "(" + baseUri + ")";
    }
}
