package com.yourname.lb;

import com.yourname.lb.backend.Backend;
import com.yourname.lb.backend.BackendPool;
import com.yourname.lb.backend.BackendSpec;
import com.yourname.lb.backend.SlowStart;
import com.yourname.lb.health.ActiveHealthChecker;
import com.yourname.lb.health.PassiveHealthTracker;
import com.yourname.lb.proxy.BackendTransport;
import com.yourname.lb.proxy.HttpClientTransport;
import com.yourname.lb.proxy.PoolBackendSelector;
import com.yourname.lb.proxy.ProxyHandler;
import com.yourname.lb.proxy.ProxyServer;
import com.yourname.lb.proxy.RetryExecutor;
import com.yourname.lb.strategy.LoadBalancingStrategy;
import com.yourname.lb.util.Ticker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Builds and owns every component, and starts/stops them in the right order.
 * Tests create one of these on port 0; {@link Main} creates one from the command line.
 */
public final class LoadBalancer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LoadBalancer.class);

    private final LbOptions options;
    private final Ticker ticker;
    private final BackendPool pool;
    private final PoolBackendSelector selector;
    private final BackendTransport transport;
    private final BackendTransport healthTransport;
    private final ActiveHealthChecker healthChecker;
    private final ProxyServer proxyServer;

    public LoadBalancer(LbOptions options, List<BackendSpec> backends, LoadBalancingStrategy strategy)
            throws IOException {
        this(options, backends, strategy, Ticker.SYSTEM);
    }

    public LoadBalancer(LbOptions options, List<BackendSpec> backends, LoadBalancingStrategy strategy, Ticker ticker)
            throws IOException {
        this.options = options;
        this.ticker = ticker;
        this.pool = new BackendPool(backends.stream().map(this::newBackend).toList());
        this.selector = new PoolBackendSelector(pool, strategy, new SlowStart(options.slowStart(), ticker));
        this.transport = new HttpClientTransport(options.proxy().connectTimeout());
        this.healthTransport = new HttpClientTransport(options.healthCheck().timeout());
        this.healthChecker = new ActiveHealthChecker(pool, healthTransport, options.healthCheck());
        PassiveHealthTracker passive = new PassiveHealthTracker(options.serverErrorsAreFailures());
        RetryExecutor executor = new RetryExecutor(selector, transport, options.proxy(), options.retry(),
                passive, RetryExecutor.RetryListener.NONE);
        this.proxyServer = new ProxyServer(options.proxy().port(),
                new ProxyHandler(executor, options.proxy(), passive));
    }

    /** Creates a live backend with this load balancer's circuit breaker settings and clock. */
    public Backend newBackend(BackendSpec spec) {
        return new Backend(spec.id(), spec.url(), spec.weight(), options.circuitBreaker(), ticker);
    }

    public LoadBalancer start() {
        healthChecker.start();
        proxyServer.start();
        return this;
    }

    public int port() {
        return proxyServer.port();
    }

    public BackendPool pool() {
        return pool;
    }

    public PoolBackendSelector selector() {
        return selector;
    }

    public ActiveHealthChecker healthChecker() {
        return healthChecker;
    }

    /**
     * Stop sending new requests to a backend; in-flight requests finish.
     *
     * @return completes when nothing is in flight; empty if no such backend
     */
    public Optional<CompletableFuture<Void>> drain(String id) {
        return pool.find(id).map(b -> {
            log.info("Draining {} ({} in flight)", b, b.activeRequests());
            return b.startDraining();
        });
    }

    public boolean undrain(String id) {
        return pool.find(id).map(b -> {
            b.stopDraining();
            log.info("Undrained {}: back in rotation", b);
            return true;
        }).orElse(false);
    }

    /**
     * Graceful removal: drain, wait for in-flight requests (up to {@code timeout}), then remove.
     * Removes anyway when the timeout passes, so one stuck request can't block a deploy forever.
     *
     * @return completes with true if it drained cleanly, false if it timed out; empty if no such backend
     */
    public Optional<CompletableFuture<Boolean>> drainAndRemove(String id, Duration timeout) {
        return drain(id).map(drained -> drained
                .thenApply(v -> true)
                .completeOnTimeout(false, timeout.toMillis(), TimeUnit.MILLISECONDS)
                .thenApply(clean -> {
                    pool.remove(id);
                    if (clean) {
                        log.info("Removed {} after draining", id);
                    } else {
                        log.warn("Removed {} after drain timeout of {} ms with requests still in flight",
                                id, timeout.toMillis());
                    }
                    return clean;
                }));
    }

    /** Stop taking traffic, let in-flight requests finish (up to the grace period), then release resources. */
    public void stop(int graceSeconds) {
        healthChecker.close();
        proxyServer.stop(graceSeconds);
        transport.close();
        healthTransport.close();
    }

    @Override
    public void close() {
        stop(0);
    }
}
