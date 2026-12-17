package io.github.raj_diwate.lb.proxy;

import java.util.Set;

/**
 * When a failed attempt may be repeated on another backend.
 *
 * <p>The core rule is <b>idempotency</b>. If a request might already have reached a backend,
 * repeating it is only safe when doing it twice has the same effect as doing it once:
 * {@code GET, HEAD, PUT, DELETE, OPTIONS}. A {@code POST /payments} that timed out may well
 * have charged the card; sending it again could charge it twice.
 *
 * <p>The one exception: if the TCP connection was never established, the backend never saw
 * the request, so even a POST is safe to send elsewhere ({@code retryNonIdempotentOnConnectFailure}).
 *
 * @param maxRetries      extra attempts after the first (so max attempts = 1 + maxRetries);
 *                        each goes to a backend not yet tried by this request
 * @param retryOnStatuses backend responses that trigger a retry of an idempotent request
 *                        (typically 502/503/504: the backend itself says "not me right now")
 */
public record RetryPolicy(
        int maxRetries,
        boolean retryNonIdempotentOnConnectFailure,
        Set<Integer> retryOnStatuses) {

    public RetryPolicy {
        if (maxRetries < 0 || maxRetries > 10) {
            throw new IllegalArgumentException("maxRetries must be 0..10");
        }
        retryOnStatuses = Set.copyOf(retryOnStatuses);
    }

    public static RetryPolicy defaults() {
        return new RetryPolicy(2, true, Set.of(502, 503, 504));
    }

    public static RetryPolicy none() {
        return new RetryPolicy(0, false, Set.of());
    }

    /** May a request that failed this way be sent to another backend? (Attempt count checked separately.) */
    public boolean mayRetry(RequestContext ctx, UpstreamFailure failure) {
        if (!failure.requestMayHaveBeenSent()) {
            return ctx.isIdempotent() || retryNonIdempotentOnConnectFailure;
        }
        return ctx.isIdempotent();
    }

    /** May a request that got this response be sent to another backend instead? */
    public boolean mayRetry(RequestContext ctx, int status) {
        return ctx.isIdempotent() && retryOnStatuses.contains(status);
    }
}
