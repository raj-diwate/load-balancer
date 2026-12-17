package com.yourname.lb.backend;

import java.net.URI;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One upstream server the load balancer can send traffic to, plus its live state.
 *
 * <p><b>Thread safety:</b> one instance is shared by every request thread, the health checker
 * and the admin API, so every mutable field is either {@code volatile} (single writes, many
 * readers) or atomic (read-modify-write from many threads). Identity ({@code id}, {@code baseUri})
 * is final.
 *
 * <p>Later stages add health state, the circuit breaker, slow start and the draining flag here.
 */
public final class Backend {

    private final String id;
    private final URI baseUri;

    /** Relative share of traffic for weighted strategies. Changeable at runtime (hot reload). */
    private volatile int weight;

    /** Requests currently being proxied to this backend: the signal for least-connections. */
    private final AtomicInteger activeRequests = new AtomicInteger();

    public Backend(String id, URI baseUri) {
        this(id, baseUri, 1);
    }

    public Backend(String id, URI baseUri, int weight) {
        this.id = Objects.requireNonNull(id, "id");
        this.baseUri = normalize(Objects.requireNonNull(baseUri, "baseUri"));
        setWeight(weight);
    }

    public String id() {
        return id;
    }

    public URI baseUri() {
        return baseUri;
    }

    public int weight() {
        return weight;
    }

    public void setWeight(int weight) {
        if (weight < 1 || weight > 1000) {
            throw new IllegalArgumentException("weight must be 1..1000, got " + weight + " for " + id);
        }
        this.weight = weight;
    }

    /**
     * Weight the strategies should actually use. Equal to {@link #weight()} for now; stage 3's
     * slow start lowers it temporarily for a backend that just recovered.
     */
    public int effectiveWeight() {
        return weight;
    }

    public int activeRequests() {
        return activeRequests.get();
    }

    /**
     * Call when a request starts being sent to this backend. Always pair with {@link #release()}
     * in a finally block, or least-connections will think the backend is busy forever.
     */
    public void acquire() {
        activeRequests.incrementAndGet();
    }

    public void release() {
        activeRequests.decrementAndGet();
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

    /** Backends are identified by id: the same id means the same backend, even if its weight changed. */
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
