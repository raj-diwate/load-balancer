package io.github.raj_diwate.lb.proxy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.github.raj_diwate.lb.health.PassiveHealthTracker;
import io.github.raj_diwate.lb.sticky.StickySessions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Handles one client request end to end:
 * read body → {@link RetryExecutor} (choose backend, forward, retry) → stream response back.
 *
 * <p>Runs on a virtual thread (one per request), so blocking calls here are fine: while this
 * thread waits for the backend, the JVM parks it and the carrier OS thread serves other requests.
 *
 * <p><b>Status codes the proxy itself produces:</b>
 * <ul>
 *   <li><b>502 Bad Gateway</b>: a backend couldn't be reached, reset the connection, or sent
 *       garbage, and no retry succeeded.</li>
 *   <li><b>503 Service Unavailable</b>: no backend is eligible at all (all unhealthy, open
 *       circuits or draining). Sent with {@code Retry-After}.</li>
 *   <li><b>504 Gateway Timeout</b>: a backend accepted the request but didn't answer in time.</li>
 *   <li><b>413</b> body too large, <b>500</b> bug in the proxy itself.</li>
 * </ul>
 */
public final class ProxyHandler implements HttpHandler {

    private static final Logger log = LoggerFactory.getLogger(ProxyHandler.class);
    private static final Logger access = LoggerFactory.getLogger("access");

    private final RetryExecutor executor;
    private final ProxySettings settings;
    private final PassiveHealthTracker passive;
    private final ProxyMetrics metrics;
    private final StickySessions sticky;

    public ProxyHandler(RetryExecutor executor, ProxySettings settings, PassiveHealthTracker passive,
                        ProxyMetrics metrics, StickySessions sticky) {
        this.executor = executor;
        this.settings = settings;
        this.passive = passive;
        this.metrics = metrics;
        this.sticky = sticky;
    }

    /** Mutable per-request facts for the access log. */
    private static final class Outcome {
        int status = 500;
        String backendId = "-";
        int attempts = 0;
    }

    /**
     * Headers are already on the wire and the body broke. Throwing this out of
     * {@link #handle} <i>without</i> closing the exchange makes the JDK server drop the
     * connection, so the client sees an error instead of a silently truncated body.
     */
    private static final class ResponseAbortedException extends IOException {
        ResponseAbortedException(Throwable cause) {
            super(cause);
        }
    }

    /**
     * Writing to the client failed: they hung up (closed the tab, timed out, cancelled). Not the
     * backend's fault, so it must not count against the backend's health. Logged as 499, nginx's
     * convention for "client closed request".
     */
    private static final class ClientGoneException extends IOException {
        ClientGoneException(Throwable cause) {
            super(cause);
        }
    }

    static final int CLIENT_CLOSED_REQUEST = 499;

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        long start = System.nanoTime();
        String requestId = RequestContext.resolveRequestId(
                exchange.getRequestHeaders().getFirst(HeaderPolicy.X_REQUEST_ID));
        Outcome outcome = new Outcome();
        boolean aborted = false;
        metrics.onRequestStart();
        try {
            process(exchange, requestId, start, outcome);
        } catch (ResponseAbortedException e) {
            aborted = true;
            throw e; // do NOT close the exchange: the server will kill the connection
        } catch (ClientGoneException e) {
            aborted = true;
            outcome.status = CLIENT_CLOSED_REQUEST;
            log.debug("[{}] Client went away before the response was complete: {}", requestId, e.getCause().toString());
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // shutting down: keep the interrupt visible
            outcome.status = 503;
            trySendError(exchange, requestId, 503, "Service Unavailable", "Load balancer is shutting down");
        } catch (Exception e) {
            log.error("[{}] Unexpected error", requestId, e);
            outcome.status = 500;
            trySendError(exchange, requestId, 500, "Internal Server Error", "Unexpected proxy error");
        } finally {
            if (!aborted) {
                exchange.close();
            }
            long nanos = System.nanoTime() - start;
            metrics.onRequestEnd(outcome.status, nanos, aborted && outcome.status != CLIENT_CLOSED_REQUEST);
            long micros = nanos / 1_000;
            access.info("{} {} {} {} -> {} {} {}us attempts={}{}", requestId, remoteIp(exchange),
                    exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    outcome.backendId, outcome.status, micros, outcome.attempts, aborted ? " ABORTED" : "");
        }
    }

    private void process(HttpExchange exchange, String requestId, long start, Outcome outcome)
            throws IOException, InterruptedException {
        byte[] body = readBody(exchange.getRequestBody(), settings.maxRequestBodyBytes());
        if (body == null) {
            outcome.status = sendError(exchange, requestId, 413, "Payload Too Large",
                    "Request body exceeds " + settings.maxRequestBodyBytes() + " bytes");
            return;
        }
        RequestContext ctx = buildContext(exchange, requestId, body, start);

        ForwardResult result = executor.execute(ctx);
        outcome.attempts = result.attempts();
        switch (result) {
            case ForwardResult.Failure f -> {
                outcome.backendId = f.backendId();
                outcome.status = sendError(exchange, requestId, f.status(), f.error(), f.message());
            }
            case ForwardResult.Success s -> {
                outcome.backendId = s.backend().id();
                outcome.status = s.response().status();
                try (s) { // releases the backend's in-flight slot after the last byte
                    writeResponse(exchange, ctx, s);
                }
            }
        }
    }

    private void writeResponse(HttpExchange exchange, RequestContext ctx, ForwardResult.Success s)
            throws IOException {
        ForwardResponse response = s.response();
        var out = exchange.getResponseHeaders();
        HeaderPolicy.forwardResponseHeaders(response.headers()).forEach(out::put);
        out.set(HeaderPolicy.X_REQUEST_ID, ctx.requestId());
        // add, not set: the backend may have its own Set-Cookie headers
        sticky.setCookieFor(ctx, s.backend()).ifPresent(c -> out.add("Set-Cookie", c));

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
        try {
            exchange.sendResponseHeaders(status, length);
        } catch (IOException e) {
            throw new ClientGoneException(e);
        }
        if (noBody || length == -1) {
            return;
        }

        // Hand-written copy loop instead of transferTo(): a failure can come from either end,
        // and only a failed READ is the backend's fault. A failed WRITE means the client left.
        OutputStream os = exchange.getResponseBody();
        InputStream in = response.body();
        byte[] buf = new byte[16 * 1024];
        while (true) {
            int n;
            try {
                n = in.read(buf);
            } catch (IOException e) {
                UpstreamFailure failure = UpstreamFailure.classify(e);
                log.warn("[{}] Response from {} broke mid-body ({}): {}", ctx.requestId(), s.backend().id(),
                        failure, e.toString());
                passive.onError(s.backend(), failure);
                metrics.onUpstreamError(s.backend(), failure);
                throw new ResponseAbortedException(e);
            }
            if (n < 0) {
                break;
            }
            try {
                os.write(buf, 0, n);
            } catch (IOException e) {
                throw new ClientGoneException(e);
            }
        }
        try {
            os.close(); // completes the response (final chunk / length check)
        } catch (IOException e) {
            throw new ClientGoneException(e);
        }
    }

    private RequestContext buildContext(HttpExchange exchange, String requestId, byte[] body, long start) {
        var uri = exchange.getRequestURI();
        return new RequestContext(
                requestId,
                remoteIp(exchange),
                settings.scheme(),
                exchange.getRequestHeaders().getFirst("Host"),
                exchange.getRequestMethod().toUpperCase(Locale.ROOT),
                uri.getRawPath(),
                uri.getRawQuery(),
                exchange.getRequestHeaders(),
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
