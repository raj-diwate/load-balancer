package com.yourname.lb;

import com.yourname.lb.health.CircuitBreakerSettings;
import com.yourname.lb.health.HealthCheckSettings;
import com.yourname.lb.proxy.ProxySettings;
import com.yourname.lb.proxy.RetryPolicy;

import java.time.Duration;

/**
 * All tunables in one immutable bundle. Stage 6 builds this from config.yaml.
 *
 * @param slowStart               ramp-up time for recovered backends (0 = off)
 * @param serverErrorsAreFailures whether 5xx responses count as passive failures
 * @param drainTimeout            how long drain-and-remove waits for in-flight requests
 * @param adminPort               port for /metrics and /admin (0 = any free port, -1 = disabled)
 */
public record LbOptions(
        ProxySettings proxy,
        HealthCheckSettings healthCheck,
        CircuitBreakerSettings circuitBreaker,
        RetryPolicy retry,
        Duration slowStart,
        boolean serverErrorsAreFailures,
        Duration drainTimeout,
        int adminPort) {

    /**
     * Sensible defaults. {@code port == 0} means "any free port" and then the admin port is
     * also picked freely, so parallel tests never collide on 9090.
     */
    public static LbOptions defaults(int port) {
        return new LbOptions(ProxySettings.defaults(port), HealthCheckSettings.defaults(),
                CircuitBreakerSettings.defaults(), RetryPolicy.defaults(), Duration.ofSeconds(30), true,
                Duration.ofSeconds(30), port == 0 ? 0 : 9090);
    }

    public LbOptions withProxy(ProxySettings p) {
        return new LbOptions(p, healthCheck, circuitBreaker, retry, slowStart, serverErrorsAreFailures, drainTimeout, adminPort);
    }

    public LbOptions withHealthCheck(HealthCheckSettings h) {
        return new LbOptions(proxy, h, circuitBreaker, retry, slowStart, serverErrorsAreFailures, drainTimeout, adminPort);
    }

    public LbOptions withCircuitBreaker(CircuitBreakerSettings c) {
        return new LbOptions(proxy, healthCheck, c, retry, slowStart, serverErrorsAreFailures, drainTimeout, adminPort);
    }

    public LbOptions withRetry(RetryPolicy r) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, r, slowStart, serverErrorsAreFailures, drainTimeout, adminPort);
    }

    public LbOptions withSlowStart(Duration d) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, retry, d, serverErrorsAreFailures, drainTimeout, adminPort);
    }

    public LbOptions withDrainTimeout(Duration d) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, retry, slowStart, serverErrorsAreFailures, d, adminPort);
    }

    public LbOptions withAdminPort(int port) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, retry, slowStart, serverErrorsAreFailures, drainTimeout, port);
    }
}
