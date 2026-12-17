import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A tiny fake backend for demos and manual testing. JDK only, single file, run it directly:
 *
 * <pre>
 *   java demo-backends/DemoBackend.java --port 9001 --name b1
 * </pre>
 *
 * Endpoints:
 * <ul>
 *   <li>{@code GET  /health}            200 "UP", or 503 when mode is unhealthy</li>
 *   <li>{@code POST /echo}              returns the request body as-is</li>
 *   <li>{@code GET  /slow?ms=3000}      waits, then answers</li>
 *   <li>{@code GET  /fail?rate=0.3}     answers 500 with the given probability</li>
 *   <li>{@code GET  /status/418}        answers with that status</li>
 *   <li>{@code POST /mode/{m}}          m = healthy | unhealthy | slow | failing</li>
 *   <li>{@code anything else}           JSON describing the request (server name, headers...)</li>
 * </ul>
 * Mode "slow" delays every request (except /mode) by --slow-ms (default 2000).
 * Mode "failing" makes every request (except /mode) return 500, including /health.
 */
public class DemoBackend {

    enum Mode { HEALTHY, UNHEALTHY, SLOW, FAILING }

    private static final AtomicReference<Mode> MODE = new AtomicReference<>(Mode.HEALTHY);
    private static final AtomicLong REQUESTS = new AtomicLong();
    private static String name;
    private static long slowMs;

    public static void main(String[] args) throws IOException {
        // Without this the JDK HttpServer keeps Nagle's algorithm on, and small responses wait
        // ~40 ms for a delayed ACK. Must be set before the first HttpServer is created.
        if (System.getProperty("sun.net.httpserver.nodelay") == null) {
            System.setProperty("sun.net.httpserver.nodelay", "true");
        }
        Map<String, String> opts = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            opts.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        int port = Integer.parseInt(opts.getOrDefault("port", System.getenv().getOrDefault("PORT", "9001")));
        name = opts.getOrDefault("name", System.getenv().getOrDefault("NAME", "backend-" + port));
        slowMs = Long.parseLong(opts.getOrDefault("slow-ms", "2000"));

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", DemoBackend::handle);
        server.start();
        System.out.printf("DemoBackend '%s' listening on port %d%n", name, port);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(1)));
    }

    private static void handle(HttpExchange ex) throws IOException {
        try (ex) {
            long n = REQUESTS.incrementAndGet();
            String path = ex.getRequestURI().getPath();
            Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
            byte[] body = ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().set("X-Backend", name);

            if (path.startsWith("/mode/") && "POST".equals(ex.getRequestMethod())) {
                Mode m = Mode.valueOf(path.substring("/mode/".length()).toUpperCase());
                MODE.set(m);
                System.out.printf("[%s] mode -> %s%n", name, m);
                send(ex, 200, "text/plain", ("mode=" + m + "\n").getBytes(StandardCharsets.UTF_8));
                return;
            }

            Mode mode = MODE.get();
            if (mode == Mode.SLOW) {
                sleep(slowMs);
            }
            if (mode == Mode.FAILING) {
                send(ex, 500, "text/plain", ("simulated failure from " + name + "\n").getBytes(StandardCharsets.UTF_8));
                return;
            }

            switch (path) {
                case "/health" -> {
                    if (mode == Mode.UNHEALTHY) {
                        send(ex, 503, "text/plain", "DOWN\n".getBytes(StandardCharsets.UTF_8));
                    } else {
                        send(ex, 200, "text/plain", "UP\n".getBytes(StandardCharsets.UTF_8));
                    }
                }
                case "/echo" -> {
                    String ct = ex.getRequestHeaders().getFirst("Content-Type");
                    send(ex, 200, ct == null ? "application/octet-stream" : ct, body);
                }
                case "/slow" -> {
                    sleep(Long.parseLong(query.getOrDefault("ms", "3000")));
                    send(ex, 200, "application/json", describe(ex, n, body.length));
                }
                case "/fail" -> {
                    double rate = Double.parseDouble(query.getOrDefault("rate", "0.5"));
                    if (ThreadLocalRandom.current().nextDouble() < rate) {
                        send(ex, 500, "text/plain", ("random failure from " + name + "\n").getBytes(StandardCharsets.UTF_8));
                    } else {
                        send(ex, 200, "application/json", describe(ex, n, body.length));
                    }
                }
                default -> {
                    if (path.startsWith("/status/")) {
                        int code = Integer.parseInt(path.substring("/status/".length()));
                        send(ex, code, "application/json", describe(ex, n, body.length));
                    } else {
                        send(ex, 200, "application/json", describe(ex, n, body.length));
                    }
                }
            }
        } catch (RuntimeException e) {
            send(ex, 400, "text/plain", (e + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    /** JSON description of the request, so you can see exactly what the load balancer forwarded. */
    private static byte[] describe(HttpExchange ex, long n, int bodyLength) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"server\": \"").append(esc(name)).append("\",\n")
          .append("  \"requestNumber\": ").append(n).append(",\n")
          .append("  \"method\": \"").append(ex.getRequestMethod()).append("\",\n")
          .append("  \"uri\": \"").append(esc(ex.getRequestURI().toString())).append("\",\n")
          .append("  \"bodyBytes\": ").append(bodyLength).append(",\n")
          .append("  \"headers\": {");
        boolean first = true;
        for (var e : new TreeMap<>(ex.getRequestHeaders()).entrySet()) {
            sb.append(first ? "\n" : ",\n").append("    \"").append(esc(e.getKey())).append("\": \"")
              .append(esc(String.join(", ", e.getValue()))).append('"');
            first = false;
        }
        sb.append("\n  }\n}\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void send(HttpExchange ex, int status, String contentType, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        boolean noBody = "HEAD".equals(ex.getRequestMethod()) || status == 204 || status == 304 || body.length == 0;
        ex.sendResponseHeaders(status, noBody ? -1 : body.length);
        if (!noBody) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(k, v);
        }
        return out;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
