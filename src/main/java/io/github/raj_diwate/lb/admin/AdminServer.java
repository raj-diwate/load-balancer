package io.github.raj_diwate.lb.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.config.ConfigException;
import io.github.raj_diwate.lb.config.ConfigMapper;
import io.github.raj_diwate.lb.config.ConfigValidator;
import io.github.raj_diwate.lb.config.LbConfig;
import io.github.raj_diwate.lb.config.ReloadResult;
import io.github.raj_diwate.lb.metrics.PrometheusFormatter;
import io.github.raj_diwate.lb.metrics.StatusReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Operations API, on its own port so it is never reachable through the public proxy port.
 *
 * <pre>
 * GET    /metrics                         Prometheus text format
 * GET    /health                          liveness of the LB itself
 * GET    /admin/status                    JSON snapshot
 * GET    /admin/backends                  backend list with live state
 * POST   /admin/backends                  {"id":"b4","url":"http://...","weight":1}  add
 * PATCH  /admin/backends/{id}             {"weight":3}                               change weight
 * DELETE /admin/backends/{id}[?timeoutMs=]  drain, then remove (202 Accepted)
 * POST   /admin/backends/{id}/drain       stop new traffic, let in-flight finish
 * POST   /admin/backends/{id}/undrain     back into rotation
 * POST   /admin/reload                    re-read config.yaml now
 * </pre>
 *
 * <p><b>Auth:</b> if {@code server.adminToken} is set, every mutating call needs
 * {@code Authorization: Bearer <token>}; read-only GETs stay open so Prometheus can scrape.
 *
 * <p><b>Runtime changes are not written back to config.yaml.</b> The file stays the source of
 * truth: the next reload makes the pool match the file again. Use the API for incidents (drain a
 * bad node now), and the file for permanent changes.
 */
public final class AdminServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AdminServer.class);

    private final HttpServer server;
    private final ExecutorService executor;
    private final LoadBalancer lb;
    private final ObjectMapper json = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public AdminServer(int port, LoadBalancer lb) throws IOException {
        this.lb = lb;
        this.server = HttpServer.create(new InetSocketAddress(port), 64);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", this::dispatch);
    }

    public void start() {
        server.start();
        log.info("Admin/metrics listening on port {}", port());
    }

    public int port() {
        return server.getAddress().getPort();
    }

    /** A response to send: status + JSON-able body (or plain text when body is a String with a content type). */
    private record Reply(int status, Object body, String contentType) {
        static Reply json(int status, Object body) {
            return new Reply(status, body, "application/json");
        }

        static Reply error(int status, String message, List<String> details) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("error", message);
            if (details != null && !details.isEmpty()) {
                m.put("details", details);
            }
            return json(status, m);
        }

        static Reply error(int status, String message) {
            return error(status, message, null);
        }
    }

    private void dispatch(HttpExchange ex) throws IOException {
        try (ex) {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            byte[] body = ex.getRequestBody().readAllBytes();
            Reply reply;
            try {
                boolean readOnly = method.equals("GET") || method.equals("HEAD");
                if (!readOnly && !authorized(ex)) {
                    ex.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                    reply = Reply.error(401, "Missing or invalid admin token");
                } else {
                    reply = route(method, path, body, ex.getRequestURI().getRawQuery());
                }
            } catch (BadRequest e) {
                reply = Reply.error(400, e.getMessage(), e.details);
            } catch (RuntimeException e) {
                log.error("Admin request {} {} failed", method, path, e);
                reply = Reply.error(500, "Internal error: " + e.getMessage());
            }
            if (!method.equals("GET") && !method.equals("HEAD") && reply.status() < 400) {
                log.info("Admin: {} {} -> {}", method, path, reply.status());
            }
            send(ex, reply);
        }
    }

    private Reply route(String method, String path, byte[] body, String query) throws IOException {
        String[] parts = path.replaceAll("/+$", "").split("/"); // "/admin/backends/b1/drain" → ["", admin, backends, b1, drain]
        return switch (path.replaceAll("/+$", "")) {
            case "/metrics" -> method.equals("GET") || method.equals("HEAD")
                    ? new Reply(200, PrometheusFormatter.format(lb.metrics(), lb.pool().all(),
                    lb.selector().strategy().name(), lb.slowStart()), PrometheusFormatter.CONTENT_TYPE)
                    : notAllowed("GET");
            case "/health" -> new Reply(200, "UP\n", "text/plain");
            case "/admin/status" -> method.equals("GET") ? Reply.json(200, statusReport()) : notAllowed("GET");
            case "/admin/reload" -> method.equals("POST") ? reload() : notAllowed("POST");
            case "/admin/backends" -> switch (method) {
                case "GET" -> Reply.json(200, statusReport().get("backends"));
                case "POST" -> addBackend(body);
                default -> notAllowed("GET, POST");
            };
            default -> {
                if (parts.length >= 4 && parts[1].equals("admin") && parts[2].equals("backends")) {
                    yield backendRoute(method, parts, body, query);
                }
                yield Reply.error(404, "Not Found");
            }
        };
    }

    private Reply backendRoute(String method, String[] parts, byte[] body, String query) throws IOException {
        String id = parts[3];
        Optional<Backend> found = lb.pool().find(id);
        if (found.isEmpty()) {
            return Reply.error(404, "No backend with id '" + id + "'");
        }
        Backend b = found.get();
        if (parts.length == 4) {
            return switch (method) {
                case "PATCH" -> setWeight(b, body);
                case "DELETE" -> remove(b, query);
                default -> notAllowed("PATCH, DELETE");
            };
        }
        if (parts.length == 5 && method.equals("POST")) {
            return switch (parts[4]) {
                case "drain" -> {
                    lb.drain(id);
                    yield Reply.json(202, Map.of("id", id, "draining", true, "inFlight", b.activeRequests()));
                }
                case "undrain" -> {
                    lb.undrain(id);
                    yield Reply.json(200, Map.of("id", id, "draining", false));
                }
                default -> Reply.error(404, "Not Found");
            };
        }
        return parts.length == 5 ? notAllowed("POST") : Reply.error(404, "Not Found");
    }

    private Reply addBackend(byte[] body) throws IOException {
        LbConfig.BackendConfig cfg = parse(body, LbConfig.BackendConfig.class);
        List<String> problems = ConfigValidator.validateBackend(cfg, "backend");
        if (!problems.isEmpty()) {
            throw new BadRequest("Invalid backend", problems);
        }
        if (lb.pool().find(cfg.id()).isPresent()) {
            return Reply.error(409, "Backend '" + cfg.id() + "' already exists");
        }
        Backend added = lb.addBackend(ConfigMapper.backend(cfg));
        return Reply.json(201, Map.of("id", added.id(), "url", added.baseUri().toString(), "weight", added.weight(),
                "note", "runtime change: not saved to config.yaml"));
    }

    private Reply setWeight(Backend b, byte[] body) throws IOException {
        JsonNode node = parse(body, JsonNode.class);
        JsonNode w = node.get("weight");
        if (w == null || !w.canConvertToInt() || !w.isIntegralNumber() || w.asInt() < 1 || w.asInt() > 1000) {
            throw new BadRequest("Body must be {\"weight\": <1..1000>}", null);
        }
        int old = b.weight();
        b.setWeight(w.asInt());
        return Reply.json(200, Map.of("id", b.id(), "weight", b.weight(), "previousWeight", old));
    }

    private Reply remove(Backend b, String query) {
        Duration timeout = lb.drainTimeout();
        if (query != null && query.startsWith("timeoutMs=")) {
            try {
                timeout = Duration.ofMillis(Long.parseLong(query.substring("timeoutMs=".length())));
            } catch (NumberFormatException e) {
                throw new BadRequest("timeoutMs must be a number", null);
            }
        }
        lb.drainAndRemove(b.id(), timeout);
        // 202 Accepted: the removal finishes asynchronously once in-flight requests are done.
        return Reply.json(202, Map.of("id", b.id(), "removing", true, "inFlight", b.activeRequests(),
                "drainTimeoutMs", timeout.toMillis()));
    }

    private Reply reload() {
        if (!lb.hasConfigFile()) {
            return Reply.error(409, "Load balancer was not started from a config file");
        }
        try {
            ReloadResult r = lb.reloadFromFile();
            return Reply.json(200, Map.of("applied", r.applied(), "restartRequired", r.restartRequired()));
        } catch (ConfigException e) {
            return Reply.error(400, "Config rejected; the running config is unchanged", e.problems());
        }
    }

    private Map<String, Object> statusReport() {
        return StatusReport.build(lb.metrics(), lb.pool().all(), lb.selector().strategy().name(), lb.slowStart());
    }

    private <T> T parse(byte[] body, Class<T> type) {
        try {
            T value = json.readValue(body, type);
            if (value == null) {
                throw new BadRequest("Request body is required", null);
            }
            return value;
        } catch (JsonProcessingException e) {
            throw new BadRequest("Invalid JSON: " + e.getOriginalMessage(), null);
        } catch (IOException e) {
            throw new BadRequest("Unreadable body", null);
        }
    }

    /** Constant-time comparison, so response timing doesn't reveal how much of a guess was right. */
    private boolean authorized(HttpExchange ex) {
        String token = lb.adminToken();
        if (token == null) {
            return true;
        }
        String header = ex.getRequestHeaders().getFirst("Authorization");
        String presented = header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
        return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8));
    }

    private static Reply notAllowed(String allow) {
        return new Reply(405, Map.of("error", "Method Not Allowed", "allow", allow), "application/json");
    }

    private void send(HttpExchange ex, Reply reply) throws IOException {
        String text = reply.body() instanceof String s ? s : json.writeValueAsString(reply.body()) + "\n";
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", reply.contentType());
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        if (reply.status() == 405 && reply.body() instanceof Map<?, ?> m) {
            ex.getResponseHeaders().set("Allow", String.valueOf(m.get("allow")));
        }
        if ("HEAD".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(reply.status(), -1);
            return;
        }
        ex.sendResponseHeaders(reply.status(), bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static final class BadRequest extends RuntimeException {
        final List<String> details;

        BadRequest(String message, List<String> details) {
            super(message);
            this.details = details;
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }
}
