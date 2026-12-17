package io.github.raj_diwate.lb.health;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.UpstreamFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Passive health checking: judges backends by the outcome of real requests and feeds the
 * per-backend {@link CircuitBreaker}.
 *
 * <p>What counts as a failure is a policy decision, kept here in one place:
 * <ul>
 *   <li>connection failures, timeouts and broken responses: always;</li>
 *   <li>5xx responses: configurable (default on). A 500 can be an application bug hit by one
 *       bad input rather than a sick server, but consecutive 5xx from one backend while others
 *       answer fine is a strong signal. 4xx never counts: that's the client's mistake.</li>
 * </ul>
 */
public final class PassiveHealthTracker {

    private static final Logger log = LoggerFactory.getLogger(PassiveHealthTracker.class);

    private final boolean serverErrorsAreFailures;

    public PassiveHealthTracker(boolean serverErrorsAreFailures) {
        this.serverErrorsAreFailures = serverErrorsAreFailures;
    }

    /** The backend answered with this status. */
    public void onResponse(Backend backend, int status) {
        if (status >= 500 && serverErrorsAreFailures) {
            log.debug("Passive failure on {}: HTTP {}", backend.id(), status);
            backend.breaker().onFailure();
        } else {
            backend.breaker().onSuccess();
        }
    }

    /** The request failed at the transport level. */
    public void onError(Backend backend, UpstreamFailure failure) {
        log.debug("Passive failure on {}: {}", backend.id(), failure);
        backend.breaker().onFailure();
    }
}
