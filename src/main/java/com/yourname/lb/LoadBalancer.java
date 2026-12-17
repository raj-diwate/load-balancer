package com.yourname.lb;

import com.yourname.lb.backend.Backend;
import com.yourname.lb.proxy.BackendSelector;
import com.yourname.lb.proxy.BackendTransport;
import com.yourname.lb.proxy.HttpClientTransport;
import com.yourname.lb.proxy.ProxyHandler;
import com.yourname.lb.proxy.ProxyServer;
import com.yourname.lb.proxy.ProxySettings;

import java.io.IOException;

/**
 * Builds and owns every component, and starts/stops them in the right order.
 * Tests create one of these on port 0; {@link Main} creates one from the command line.
 */
public final class LoadBalancer implements AutoCloseable {

    private final BackendTransport transport;
    private final ProxyServer proxyServer;

    public LoadBalancer(ProxySettings settings, Backend backend) throws IOException {
        this.transport = new HttpClientTransport(settings.connectTimeout());
        ProxyHandler handler = new ProxyHandler(BackendSelector.fixed(backend), transport, settings);
        this.proxyServer = new ProxyServer(settings.port(), handler);
    }

    public LoadBalancer start() {
        proxyServer.start();
        return this;
    }

    public int port() {
        return proxyServer.port();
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
