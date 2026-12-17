package io.github.raj_diwate.lb.proxy;

import com.sun.net.httpserver.HttpServer;
import io.github.raj_diwate.lb.util.NetworkDefaults;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The public listener. Wraps the JDK's built-in {@link HttpServer} and runs every request on its
 * own virtual thread.
 *
 * <p>Why virtual threads: a proxy spends almost all its time waiting on the network. With a
 * classic pool of, say, 200 platform threads, 200 slow backend calls would block everyone else.
 * Virtual threads cost a few hundred bytes each, so "one thread per request" scales to tens of
 * thousands of concurrent requests while the code stays plain and blocking.
 */
public final class ProxyServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ProxyServer.class);

    static {
        NetworkDefaults.apply(); // TCP_NODELAY: see NetworkDefaults for the 44 ms -> 1.3 ms story
    }

    private final HttpServer server;
    private final ExecutorService executor;

    public ProxyServer(int port, ProxyHandler handler) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(port), 1024);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        server.createContext("/", handler);
        server.setExecutor(executor);
    }

    public void start() {
        server.start();
        log.info("Proxy listening on port {}", port());
    }

    /** The actual port, useful when started with port 0. */
    public int port() {
        return server.getAddress().getPort();
    }

    /**
     * Stops accepting new connections, then waits up to {@code graceSeconds} for in-flight
     * exchanges to finish before closing.
     */
    public void stop(int graceSeconds) {
        log.info("Stopping proxy (grace {}s)", graceSeconds);
        server.stop(graceSeconds);
        executor.close();
    }

    @Override
    public void close() {
        stop(0);
    }
}
