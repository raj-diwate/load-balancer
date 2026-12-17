package io.github.raj_diwate.lb.proxy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Everything the proxy knows about one incoming request, captured once and then passed to the
 * strategy, the forwarder and the metrics. Immutable, so it is safe to share between threads
 * and to reuse unchanged when a request is retried on another backend.
 *
 * @param requestId  value of X-Request-Id (client's if valid, otherwise a new UUID)
 * @param clientIp   IP address of the TCP peer
 * @param scheme     "http" or "https" as seen by the client (for X-Forwarded-Proto)
 * @param host       the Host header the client sent, may be null
 * @param method     HTTP method, upper-case
 * @param rawPath    path exactly as received (still percent-encoded)
 * @param rawQuery   query string exactly as received, or null
 * @param headers    request headers as received
 * @param body       request body, fully buffered so a retry can resend it
 * @param startNanos System.nanoTime() when the request arrived
 */
public record RequestContext(
        String requestId,
        String clientIp,
        String scheme,
        String host,
        String method,
        String rawPath,
        String rawQuery,
        Map<String, List<String>> headers,
        byte[] body,
        long startNanos) {

    /**
     * Idempotent methods: sending the same request twice has the same effect as sending it once.
     * Only these are safe to retry after a request may already have reached a backend.
     * POST and PATCH are not idempotent (think "charge the card").
     */
    private static final Set<String> IDEMPOTENT = Set.of("GET", "HEAD", "PUT", "DELETE", "OPTIONS", "TRACE");

    /** Accept client request ids only if they are short and plain, so they are safe in logs. */
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    public RequestContext {
        headers = Map.copyOf(headers);
        body = body == null ? new byte[0] : body;
    }

    public boolean isIdempotent() {
        return IDEMPOTENT.contains(method);
    }

    /** Path plus "?query", as it should be appended to the backend base URL. */
    public String pathAndQuery() {
        String path = rawPath == null || rawPath.isEmpty() ? "/" : rawPath;
        return rawQuery == null || rawQuery.isEmpty() ? path : path + "?" + rawQuery;
    }

    /** Reuse the caller's request id for end-to-end tracing when it looks safe, else create one. */
    public static String resolveRequestId(String fromClient) {
        if (fromClient != null && SAFE_REQUEST_ID.matcher(fromClient).matches()) {
            return fromClient;
        }
        return UUID.randomUUID().toString();
    }

    @Override
    public String toString() {
        // Never log the body or all headers: they may contain secrets.
        return "RequestContext[" + requestId + " " + method + " " + pathAndQuery() + " from " + clientIp + "]";
    }
}
