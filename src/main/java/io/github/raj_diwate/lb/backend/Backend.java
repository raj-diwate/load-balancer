package io.github.raj_diwate.lb.backend;

import io.github.raj_diwate.lb.health.CircuitBreaker;
import io.github.raj_diwate.lb.health.CircuitBreakerSettings;
import io.github.raj_diwate.lb.health.HealthStatus;
import io.github.raj_diwate.lb.util.Ticker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One upstream server the load balancer can send traffic to, plus its live state.
 *
 * <p><b>Thread safety:</b> one instance is shared by every request thread, the health checker
 * and the admin API, so every mutable field is either {@code volatile} (single writes, many
 * readers) or atomic (read-modify-write from many threads). Identity ({@code id}, {@code baseUri})
 * is final.
 *
 * <p>Whether a backend may take new requests combines two independent signals:
 * <ul>
 *   <li>{@link #health()}: active probes, "is the server up?"</li>
 *   <li>{@link #breaker()}: passive, real-traffic outcomes, "is it actually serving requests well?"</li>
 * </ul>
 * plus the admin-controlled {@link #isDraining() draining} flag.
 */
public final class Backend {

    private static final Logger log = LoggerFactory.getLogger(Backend.class);

    /** Sentinel for "never recovered": no slow start in effect. */
    public static final long NEVER = Long.MIN_VALUE;

    private final String id;
    private final URI baseUri;

    /** Relative share of traffic for weighted strategies. Changeable at runtime (hot reload). */
    private volatile int weight;

    /** Requests currently being proxied to this backend: the signal for least-connections. */
    private final AtomicInteger activeRequests = new AtomicInteger();

    private final HealthStatus health = new HealthStatus();
    private final CircuitBreaker breaker;
    private final Ticker ticker;

    /** When the backend last came back (health check recovery or circuit closed), for slow start. */
    private volatile long recoveredAtNanos = NEVER;

    /** Draining: no new requests, in-flight ones finish. */
    private volatile boolean draining;
    /** Completes when draining and the in-flight count reaches zero. Replaced on each new drain. */
    private volatile CompletableFuture<Void> drained = new CompletableFuture<>();

    public Backend(String id, URI baseUri) {
        this(id, baseUri, 1);
    }

    public Backend(String id, URI baseUri, int weight) {
        this(id, baseUri, weight, CircuitBreakerSettings.defaults(), Ticker.SYSTEM);
    }

    public Backend(String id, URI baseUri, int weight, CircuitBreakerSettings breakerSettings, Ticker ticker) {
        this.id = Objects.requireNonNull(id, "id");
        this.baseUri = normalize(Objects.requireNonNull(baseUri, "baseUri"));
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        setWeight(weight);
        this.breaker = new CircuitBreaker(breakerSettings, ticker, this::onBreakerChange);
    }

    private void onBreakerChange(CircuitBreaker.State from, CircuitBreaker.State to) {
        if (to == CircuitBreaker.State.OPEN) {
            log.warn("Circuit OPEN for {} ({} -> OPEN): stopping traffic", this, from);
        } else {
            log.info("Circuit {} for {} ({} -> {})", to, this, from, to);
        }
        if (from == CircuitBreaker.State.HALF_OPEN && to == CircuitBreaker.State.CLOSED) {
            markRecovered();
        }
    }

    public HealthStatus health() {
        return health;
    }

    public CircuitBreaker breaker() {
        return breaker;
    }

    /**
     * May this backend be offered to the strategy for a new request? Healthy by probes and the
     * circuit is not blocking.
     */
    public boolean isEligible() {
        return !draining && health.isHealthy() && breaker.isAvailable();
    }

    public boolean isDraining() {
        return draining;
    }

    /**
     * Stop giving this backend new requests; requests already in flight finish normally.
     *
     * @return completes once nothing is in flight (immediately if already idle)
     */
    public synchronized CompletableFuture<Void> startDraining() {
        if (!draining) {
            drained = new CompletableFuture<>();
            draining = true;
        }
        // Checked after the flag is set; see tryAcquire for why this order matters.
        if (activeRequests.get() == 0) {
            drained.complete(null);
        }
        return drained;
    }

    /** Put a draining backend back into rotation. */
    public synchronized void stopDraining() {
        draining = false;
    }

    /** Start the slow-start ramp from now. */
    public void markRecovered() {
        recoveredAtNanos = ticker.nanos();
    }

    public long recoveredAtNanos() {
        return recoveredAtNanos;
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
     * Reserve an in-flight slot for a new request; false if the backend started draining.
     *
     * <p>Race this closes: request thread R picked this backend a moment before admin thread A
     * started draining it. Both sides do "write my variable, then read the other's":
     * <pre>
     *   R: count++ ; if draining → count--, give up
     *   A: draining = true ; if count == 0 → drained
     * </pre>
     * Because both variables are volatile/atomic (sequentially consistent), at least one thread
     * sees the other's write: either R sees {@code draining} and backs off, or A sees the
     * count ≥ 1 and waits for R's release. A can never declare "drained" while R proceeds.
     * (Same idea as Dekker's mutual exclusion algorithm.)
     */
    public boolean tryAcquire() {
        activeRequests.incrementAndGet();
        if (draining) {
            release();
            return false;
        }
        return true;
    }

    /** Unconditional acquire, for tests and callers that already decided. Pair with {@link #release()}. */
    public void acquire() {
        activeRequests.incrementAndGet();
    }

    /**
     * Always call exactly once per successful acquire, in a finally block.
     *
     * <p>Order matters: read {@code draining} first, <i>then</i> re-read the count. The tempting
     * {@code if (decrementAndGet() == 0 && draining)} is wrong: the "zero" it saw can be stale by
     * the time it reads the flag. Between the two, another request may have acquired legitimately
     * (draining was still false for it), and we'd declare "drained" with that request in flight.
     * DrainingTest#drainNeverCompletesWhileARequestHoldsASlot caught exactly this. Reading the flag
     * before the count mirrors {@link #startDraining()} (set flag, then read count), so any request
     * that passed the flag check is guaranteed to be visible in the count we read.
     */
    public void release() {
        activeRequests.decrementAndGet();
        if (draining && activeRequests.get() == 0) {
            drained.complete(null);
        }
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
