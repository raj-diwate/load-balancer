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
import com.yourname.lb.strategy.LoadBalancingStrategy;
import com.yourname.lb.util.Ticker;

import java.io.IOException;
import java.util.List;

/**
 * Builds and owns every component, and starts/stops them in the right order.
 * Tests create one of these on port 0; {@link Main} creates one from the command line.
 */
public final class LoadBalancer implements AutoCloseable {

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
        this.proxyServer = new ProxyServer(options.proxy().port(),
                new ProxyHandler(selector, transport, options.proxy(), passive));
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
