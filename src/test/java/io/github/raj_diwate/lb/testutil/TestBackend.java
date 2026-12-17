package io.github.raj_diwate.lb.testutil;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-process HTTP backend for tests. It records every request it receives (so tests can
 * assert exactly what the proxy forwarded) and its reply can be swapped at runtime.
 */
public final class TestBackend implements AutoCloseable {

    /** What the backend saw. Header names are as the JDK server normalised them (e.g. "X-forwarded-for"). */
    public record Received(String method, String rawUri, Map<String, List<String>> headers, byte[] body, int remotePort) {
        public String header(String name) {
            return headers.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().get(0))
                    .findFirst().orElse(null);
        }

        public boolean hasHeader(String name) {
            return header(name) != null;
        }
    }

    @FunctionalInterface
    public interface Responder {
        void respond(HttpExchange exchange, Received request) throws IOException;
    }

    private final String name;
    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final Set<Integer> remotePorts = ConcurrentHashMap.newKeySet();
    private final AtomicInteger count = new AtomicInteger();
    private volatile Responder responder;
    /** Status answered on /health. Health probes are not recorded as traffic. */
    private volatile int healthStatus = 200;
    private volatile long healthDelayMs = 0;
    private final AtomicInteger healthChecks = new AtomicInteger();

    private TestBackend(String name, int port) throws IOException {
        this.name = name;
        this.responder = (ex, req) -> text(ex, 200, "hello from " + name);
        // Backlog 1024, like the demo backend and typical servers. With 128, a burst of 500
        // simultaneous connections overflowed the kernel accept queue under load: SYNs were dropped
        // and retransmitted after ~1 s, past the LB's 1 s connect timeout (see ProxyIT concurrency test).
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    public static TestBackend start(String name) throws IOException {
        return new TestBackend(name, 0);
    }

    /** Start on a specific port, e.g. to bring a "crashed" backend back at the same address. */
    public static TestBackend start(String name, int port) throws IOException {
        return new TestBackend(name, port);
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public TestBackend respondWith(Responder r) {
        this.responder = r;
        return this;
    }

    private void handle(HttpExchange ex) throws IOException {
        if ("/health".equals(ex.getRequestURI().getPath())) {
            try (ex) {
                healthChecks.incrementAndGet();
                ex.getRequestBody().readAllBytes();
                if (healthDelayMs > 0) {
                    sleep(healthDelayMs);
                }
                text(ex, healthStatus, healthStatus == 200 ? "UP" : "DOWN");
            }
            return;
        }
        // Not try-with-resources: if the responder throws, the exchange must stay unclosed so
        // the JDK server drops the TCP connection, like a backend process crashing mid-request.
        boolean ok = false;
        try {
            Received r = new Received(ex.getRequestMethod(), ex.getRequestURI().toString(),
                    Map.copyOf(ex.getRequestHeaders()), ex.getRequestBody().readAllBytes(),
                    ex.getRemoteAddress().getPort());
            received.add(r);
            remotePorts.add(r.remotePort());
            count.incrementAndGet();
            ex.getResponseHeaders().set("X-Backend", name);
            responder.respond(ex, r);
            ok = true;
        } finally {
            if (ok) {
                ex.close();
            }
        }
    }

    /** Responder that kills the connection without answering (backend crash mid-request). */
    public static void crash(HttpExchange ex, Received req) throws IOException {
        throw new IOException("simulated crash");
    }

    /** Sends headers and part of a chunked body, then crashes. */
    public static void crashMidBody(HttpExchange ex, Received req) throws IOException {
        ex.sendResponseHeaders(200, 0);
        ex.getResponseBody().write("partial-".repeat(100).getBytes(StandardCharsets.UTF_8));
        ex.getResponseBody().flush();
        throw new IOException("simulated crash mid-body");
    }

    public TestBackend healthStatus(int status) {
        this.healthStatus = status;
        return this;
    }

    public TestBackend healthDelayMs(long ms) {
        this.healthDelayMs = ms;
        return this;
    }

    public int healthCheckCount() {
        return healthChecks.get();
    }

    public URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    public String name() {
        return name;
    }

    public int requestCount() {
        return count.get();
    }

    public Received last() {
        return received.get(received.size() - 1);
    }

    /** Distinct client-side ports seen: 1 means every request reused one pooled connection. */
    public Set<Integer> remotePorts() {
        return remotePorts;
    }

    public void stop() {
        server.stop(0);
    }

    @Override
    public void close() {
        stop();
    }

    // ---- reply helpers ----

    public static void text(HttpExchange ex, int status, String body) throws IOException {
        bytes(ex, status, "text/plain", body.getBytes(StandardCharsets.UTF_8));
    }

    public static void bytes(HttpExchange ex, int status, String contentType, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        boolean empty = body.length == 0 || "HEAD".equals(ex.getRequestMethod()) || status == 204 || status == 304;
        ex.sendResponseHeaders(status, empty ? -1 : body.length);
        if (!empty) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        }
    }

    public static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
