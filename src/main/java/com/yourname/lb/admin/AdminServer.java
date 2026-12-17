package com.yourname.lb.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yourname.lb.LoadBalancer;
import com.yourname.lb.metrics.PrometheusFormatter;
import com.yourname.lb.metrics.StatusReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Operations endpoints, on their own port so they are never reachable through the public proxy
 * port (where every path is forwarded to a backend):
 * <ul>
 *   <li>{@code GET /metrics}: Prometheus text format, for scraping.</li>
 *   <li>{@code GET /admin/status}: JSON snapshot for humans and scripts.</li>
 *   <li>{@code GET /health}: the load balancer's own liveness (for Docker/Kubernetes probes).</li>
 * </ul>
 * Stage 6 adds the mutating admin endpoints (add/remove/drain backends, reload).
 */
public final class AdminServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AdminServer.class);

    private final HttpServer server;
    private final ExecutorService executor;
    private final LoadBalancer lb;
    private final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public AdminServer(int port, LoadBalancer lb) throws IOException {
        this.lb = lb;
        this.server = HttpServer.create(new InetSocketAddress(port), 64);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/metrics", ex -> handle(ex, this::metrics));
        server.createContext("/admin/status", ex -> handle(ex, this::status));
        server.createContext("/health", ex -> handle(ex, this::health));
        server.createContext("/", ex -> handle(ex, e -> send(e, 404, "application/json",
                "{\"error\":\"Not Found\"}\n")));
    }

    public void start() {
        server.start();
        log.info("Admin/metrics listening on port {}", port());
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange ex) throws IOException;
    }

    private void handle(HttpExchange ex, Handler h) throws IOException {
        try (ex) {
            ex.getRequestBody().readAllBytes();
            if (!"GET".equals(ex.getRequestMethod()) && !"HEAD".equals(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET, HEAD");
                send(ex, 405, "application/json", "{\"error\":\"Method Not Allowed\"}\n");
                return;
            }
            h.handle(ex);
        } catch (RuntimeException e) {
            log.error("Admin request {} failed", ex.getRequestURI(), e);
            throw e;
        }
    }

    private void metrics(HttpExchange ex) throws IOException {
        String body = PrometheusFormatter.format(lb.metrics(), lb.pool().all(), lb.selector().strategy().name(),
                lb.slowStart());
        send(ex, 200, PrometheusFormatter.CONTENT_TYPE, body);
    }

    private void status(HttpExchange ex) throws IOException {
        Map<String, Object> report = StatusReport.build(lb.metrics(), lb.pool().all(),
                lb.selector().strategy().name(), lb.slowStart());
        send(ex, 200, "application/json", json.writeValueAsString(report) + "\n");
    }

    private void health(HttpExchange ex) throws IOException {
        // Liveness of the LB process itself. Deliberately NOT "are backends healthy": an
        // orchestrator restarting the LB because backends are down would only make things worse.
        send(ex, 200, "text/plain", "UP\n");
    }

    private static void send(HttpExchange ex, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        if ("HEAD".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }
}
