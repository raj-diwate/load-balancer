package com.yourname.lb;

import com.yourname.lb.backend.Backend;
import com.yourname.lb.backend.BackendPool;
import com.yourname.lb.proxy.BackendTransport;
import com.yourname.lb.proxy.HttpClientTransport;
import com.yourname.lb.proxy.PoolBackendSelector;
import com.yourname.lb.proxy.ProxyHandler;
import com.yourname.lb.proxy.ProxyServer;
import com.yourname.lb.proxy.ProxySettings;
import com.yourname.lb.strategy.LoadBalancingStrategy;

import java.io.IOException;
import java.util.List;

/**
 * Builds and owns every component, and starts/stops them in the right order.
 * Tests create one of these on port 0; {@link Main} creates one from the command line.
 */
public final class LoadBalancer implements AutoCloseable {

    private final BackendPool pool;
    private final PoolBackendSelector selector;
    private final BackendTransport transport;
    private final ProxyServer proxyServer;

    public LoadBalancer(ProxySettings settings, List<Backend> backends, LoadBalancingStrategy strategy)
            throws IOException {
        this.pool = new BackendPool(backends);
        this.selector = new PoolBackendSelector(pool, strategy);
        this.transport = new HttpClientTransport(settings.connectTimeout());
        this.proxyServer = new ProxyServer(settings.port(), new ProxyHandler(selector, transport, settings));
    }

    public LoadBalancer start() {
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

    /** Stop taking traffic, let in-flight requests finish (up to the grace period), then release resources. */
    public void stop(int graceSeconds) {
        proxyServer.stop(graceSeconds);
        transport.close();
    }

    @Override
    public void close() {
        stop(0);
    }
}
