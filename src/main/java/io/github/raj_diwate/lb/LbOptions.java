package io.github.raj_diwate.lb;

import io.github.raj_diwate.lb.health.CircuitBreakerSettings;
import io.github.raj_diwate.lb.health.HealthCheckSettings;
import io.github.raj_diwate.lb.proxy.ProxySettings;
import io.github.raj_diwate.lb.proxy.RetryPolicy;
import io.github.raj_diwate.lb.sticky.StickySettings;

import java.time.Duration;

/**
 * All tunables in one immutable bundle, built from config.yaml by {@code ConfigMapper}
 * (or directly in tests).
 *
 * @param slowStart               ramp-up time for recovered backends (0 = off)
 * @param serverErrorsAreFailures whether 5xx responses count as passive failures
 * @param drainTimeout            how long drain-and-remove waits for in-flight requests
 * @param adminPort               port for /metrics and /admin (0 = any free port, -1 = disabled)
 * @param adminToken              bearer token required by mutating admin endpoints; null = none
 */
public record LbOptions(
        ProxySettings proxy,
        HealthCheckSettings healthCheck,
        CircuitBreakerSettings circuitBreaker,
        RetryPolicy retry,
        Duration slowStart,
        boolean serverErrorsAreFailures,
        Duration drainTimeout,
        int adminPort,
        String adminToken,
        StickySettings sticky) {

    /**
     * Sensible defaults. {@code port == 0} means "any free port" and then the admin port is
     * also picked freely, so parallel tests never collide on 9090.
     */
    public static LbOptions defaults(int port) {
        return new LbOptions(ProxySettings.defaults(port), HealthCheckSettings.defaults(),
                CircuitBreakerSettings.defaults(), RetryPolicy.defaults(), Duration.ofSeconds(30), true,
                Duration.ofSeconds(30), port == 0 ? 0 : 9090, null, StickySettings.none());
    }

    public LbOptions withProxy(ProxySettings v) {
        return new LbOptions(v, healthCheck, circuitBreaker, retry, slowStart, serverErrorsAreFailures, drainTimeout, adminPort, adminToken, sticky);
    }

    public LbOptions withHealthCheck(HealthCheckSettings v) {
        return new LbOptions(proxy, v, circuitBreaker, retry, slowStart, serverErrorsAreFailures, drainTimeout, adminPort, adminToken, sticky);
    }

    public LbOptions withCircuitBreaker(CircuitBreakerSettings v) {
        return new LbOptions(proxy, healthCheck, v, retry, slowStart, serverErrorsAreFailures, drainTimeout, adminPort, adminToken, sticky);
    }

    public LbOptions withRetry(RetryPolicy v) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, v, slowStart, serverErrorsAreFailures, drainTimeout, adminPort, adminToken, sticky);
    }

    public LbOptions withSlowStart(Duration v) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, retry, v, serverErrorsAreFailures, drainTimeout, adminPort, adminToken, sticky);
    }

    public LbOptions withDrainTimeout(Duration v) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, retry, slowStart, serverErrorsAreFailures, v, adminPort, adminToken, sticky);
    }

    public LbOptions withAdminPort(int v) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, retry, slowStart, serverErrorsAreFailures, drainTimeout, v, adminToken, sticky);
    }

    public LbOptions withAdminToken(String v) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, retry, slowStart, serverErrorsAreFailures, drainTimeout, adminPort, v, sticky);
    }

    public LbOptions withSticky(StickySettings v) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, retry, slowStart, serverErrorsAreFailures, drainTimeout, adminPort, adminToken, v);
    }
}
