package com.yourname.lb.proxy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.yourname.lb.backend.Backend;
import com.yourname.lb.health.PassiveHealthTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Handles one client request end to end:
 * read → choose backend → forward → copy response back.
 *
 * <p>Runs on a virtual thread (one per request), so blocking calls here are fine: while this
 * thread waits for the backend, the JVM parks it and the carrier OS thread serves other requests.
 */
public final class ProxyHandler implements HttpHandler {

    private static final Logger log = LoggerFactory.getLogger(ProxyHandler.class);
    private static final Logger access = LoggerFactory.getLogger("access");

    private final BackendSelector selector;
    private final BackendTransport transport;
    private final ProxySettings settings;
    private final PassiveHealthTracker passive;

    public ProxyHandler(BackendSelector selector, BackendTransport transport, ProxySettings settings,
                        PassiveHealthTracker passive) {
        this.selector = selector;
        this.transport = transport;
        this.settings = settings;
        this.passive = passive;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        long start = System.nanoTime();
        String requestId = RequestContext.resolveRequestId(
                exchange.getRequestHeaders().getFirst(HeaderPolicy.X_REQUEST_ID));
        int status = 500;
        String backendId = "-";
        try (exchange) {
            byte[] body = readBody(exchange.getRequestBody(), settings.maxRequestBodyBytes());
            if (body == null) {
                status = sendError(exchange, requestId, 413, "Payload Too Large",
                        "Request body exceeds " + settings.maxRequestBodyBytes() + " bytes");
                return;
            }
            RequestContext ctx = buildContext(exchange, requestId, body, start);

            Optional<Backend> chosen = selector.select(ctx);
            if (chosen.isEmpty()) {
                status = sendError(exchange, requestId, 503, "Service Unavailable", "No healthy backend available");
                return;
            }
            Backend backend = chosen.get();
            backendId = backend.id();
            status = forward(exchange, ctx, backend);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // shutting down: keep the interrupt visible
            status = 503;
            trySendError(exchange, requestId, 503, "Service Unavailable", "Load balancer is shutting down");
        } catch (Exception e) {
            // Anything unexpected: log with the request id so it can be found, answer 500 if still possible.
            log.error("[{}] Unexpected error", requestId, e);
            status = 500;
            trySendError(exchange, requestId, 500, "Internal Server Error", "Unexpected proxy error");
        } finally {
            long micros = (System.nanoTime() - start) / 1_000;
            access.info("{} {} {} {} -> {} {} {}us", requestId, remoteIp(exchange),
                    exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    backendId, status, micros);
        }
    }

    /** Sends the request to {@code backend} and streams the answer back. Returns the status sent. */
    private int forward(HttpExchange exchange, RequestContext ctx, Backend backend)
            throws IOException, InterruptedException {
        ForwardRequest request = new ForwardRequest(
                backend.resolve(ctx.pathAndQuery()),
                ctx.method(),
                HeaderPolicy.forwardRequestHeaders(ctx.headers(), ctx),
                ctx.body(),
                settings.readTimeout());

        // Count this request as in flight until the last body byte is written, not just until
        // headers arrive: a slow download still occupies the backend. Released in finally, so
        // an exception can never leak a count and make the backend look busy forever.
        backend.acquire();
        try {
            ForwardResponse response;
            try {
                response = transport.send(request);
            } catch (IOException e) {
                UpstreamFailure failure = UpstreamFailure.classify(e);
                passive.onError(backend, failure);
                log.warn("[{}] {} failed on {}: {} ({})", ctx.requestId(), ctx.method(), backend,
                        failure, e.toString());
                return sendError(exchange, ctx.requestId(), failure.status(), failure.reason(),
                        "Backend " + backend.id() + " " + describe(failure));
            }

            passive.onResponse(backend, response.status());
            try (response) {
                writeResponse(exchange, ctx, response);
            } catch (IOException e) {
                // Headers are already sent, so we can't change the status any more. The only honest
                // signal left is to cut the connection; the client sees a truncated response.
                log.warn("[{}] Response from {} broke mid-body: {}", ctx.requestId(), backend, e.toString());
                throw e;
            }
            return response.status();
        } finally {
            backend.release();
        }
    }

    private void writeResponse(HttpExchange exchange, RequestContext ctx, ForwardResponse response)
            throws IOException {
        var out = exchange.getResponseHeaders();
        HeaderPolicy.forwardResponseHeaders(response.headers()).forEach(out::put);
        out.set(HeaderPolicy.X_REQUEST_ID, ctx.requestId());

        int status = response.status();
        // HttpServer's length argument: -1 = no body, 0 = unknown length (chunked), n = exact length.
        boolean noBody = "HEAD".equals(ctx.method()) || status == 204 || status == 304 || (status >= 100 && status < 200);
        long length;
        if (noBody) {
            length = -1;
        } else if (response.contentLength().isPresent()) {
            long declared = response.contentLength().getAsLong();
            length = declared == 0 ? -1 : declared;
        } else {
            length = 0;
        }
        exchange.sendResponseHeaders(status, length);

        if (!noBody && length != -1) {
            try (OutputStream os = exchange.getResponseBody()) {
                response.body().transferTo(os);
            }
        }
    }

    private RequestContext buildContext(HttpExchange exchange, String requestId, byte[] body, long start) {
        var uri = exchange.getRequestURI();
        Map<String, List<String>> headers = exchange.getRequestHeaders();
        return new RequestContext(
                requestId,
                remoteIp(exchange),
                settings.scheme(),
                exchange.getRequestHeaders().getFirst("Host"),
                exchange.getRequestMethod().toUpperCase(java.util.Locale.ROOT),
                uri.getRawPath(),
                uri.getRawQuery(),
                headers,
                body,
                start);
    }

    /**
     * Reads at most {@code max} bytes. Returns null if the body is larger, so we answer 413
     * instead of buffering an unbounded amount of memory (a cheap DoS otherwise).
     */
    static byte[] readBody(InputStream in, long max) throws IOException {
        byte[] data = in.readNBytes((int) max + 1);
        return data.length > max ? null : data;
    }

    private static String describe(UpstreamFailure failure) {
        return switch (failure) {
            case CONNECT_FAILED -> "could not be reached";
            case TIMEOUT -> "did not respond in time";
            case IO_ERROR -> "returned an invalid response or closed the connection";
        };
    }

    private static String remoteIp(HttpExchange exchange) {
        InetSocketAddress remote = exchange.getRemoteAddress();
        return remote == null || remote.getAddress() == null ? "unknown" : remote.getAddress().getHostAddress();
    }

    /** Writes a small JSON error body and returns the status, for the access log. */
    static int sendError(HttpExchange exchange, String requestId, int status, String error, String message)
            throws IOException {
        byte[] json = ("{\"status\":" + status
                + ",\"error\":\"" + jsonEscape(error)
                + "\",\"message\":\"" + jsonEscape(message)
                + "\",\"requestId\":\"" + jsonEscape(requestId) + "\"}\n").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set(HeaderPolicy.X_REQUEST_ID, requestId);
        if (status == 503) {
            exchange.getResponseHeaders().set("Retry-After", "1");
        }
        if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return status;
        }
        exchange.sendResponseHeaders(status, json.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(json);
        }
        return status;
    }

    private static void trySendError(HttpExchange exchange, String requestId, int status, String error, String msg) {
        try {
            sendError(exchange, requestId, status, error, msg);
        } catch (IOException | RuntimeException ignored) {
            // Headers were probably already sent; nothing more we can tell the client.
        }
    }

    static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
