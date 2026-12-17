package io.github.raj_diwate.lb.proxy;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;

/**
 * Why a call to a backend failed. The distinction matters for two decisions:
 * <ul>
 *   <li><b>Status code</b> returned to the client: timeouts are 504, everything else 502.</li>
 *   <li><b>Retry safety</b> (stage 4): if the connection was never established, the backend
 *       never saw the request, so even a POST can be retried safely.</li>
 * </ul>
 */
public enum UpstreamFailure {

    /**
     * TCP connection could not be opened (refused, unreachable, DNS, connect timeout).
     *
     * <p>Caveat, verified in HttpClientTransportIT: for an idempotent request this can also mean
     * "sent, the connection died, the JDK resent it on a fresh connection, and that was refused",
     * because HttpClient retries idempotent requests once on its own. For non-idempotent requests
     * the JDK never does that, so for a POST this really means "never sent".
     */
    CONNECT_FAILED(502, "Bad Gateway", false),
    /** Connected, but the response did not arrive within the read timeout. */
    TIMEOUT(504, "Gateway Timeout", true),
    /** Connection reset, closed early, or malformed response after the request was sent. */
    IO_ERROR(502, "Bad Gateway", true);

    private final int status;
    private final String reason;
    private final boolean requestMayHaveBeenSent;

    UpstreamFailure(int status, String reason, boolean requestMayHaveBeenSent) {
        this.status = status;
        this.reason = reason;
        this.requestMayHaveBeenSent = requestMayHaveBeenSent;
    }

    public int status() {
        return status;
    }

    public String reason() {
        return reason;
    }

    /** False only when we know the backend never received the request. */
    public boolean requestMayHaveBeenSent() {
        return requestMayHaveBeenSent;
    }

    public static UpstreamFailure classify(Throwable t) {
        // Order matters: HttpConnectTimeoutException is a subclass of HttpTimeoutException.
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof HttpConnectTimeoutException
                    || c instanceof ConnectException
                    || c instanceof NoRouteToHostException
                    || c instanceof UnknownHostException
                    || c instanceof UnresolvedAddressException) {
                return CONNECT_FAILED;
            }
            if (c instanceof HttpTimeoutException || c instanceof StallWatchdog.StallTimeoutException) {
                return TIMEOUT;
            }
        }
        return IO_ERROR;
    }
}
