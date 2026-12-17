package com.yourname.lb;

import com.yourname.lb.health.CircuitBreakerSettings;
import com.yourname.lb.health.HealthCheckSettings;
import com.yourname.lb.proxy.ProxySettings;

import java.time.Duration;

/**
 * All tunables in one immutable bundle. Stage 6 builds this from config.yaml.
 *
 * @param slowStart             ramp-up time for recovered backends (0 = off)
 * @param serverErrorsAreFailures whether 5xx responses count as passive failures
 */
public record LbOptions(
        ProxySettings proxy,
        HealthCheckSettings healthCheck,
        CircuitBreakerSettings circuitBreaker,
        Duration slowStart,
        boolean serverErrorsAreFailures) {

    public static LbOptions defaults(int port) {
        return new LbOptions(ProxySettings.defaults(port), HealthCheckSettings.defaults(),
                CircuitBreakerSettings.defaults(), Duration.ofSeconds(30), true);
    }

    public LbOptions withProxy(ProxySettings p) {
        return new LbOptions(p, healthCheck, circuitBreaker, slowStart, serverErrorsAreFailures);
    }

    public LbOptions withHealthCheck(HealthCheckSettings h) {
        return new LbOptions(proxy, h, circuitBreaker, slowStart, serverErrorsAreFailures);
    }

    public LbOptions withCircuitBreaker(CircuitBreakerSettings c) {
        return new LbOptions(proxy, healthCheck, c, slowStart, serverErrorsAreFailures);
    }

    public LbOptions withSlowStart(Duration d) {
        return new LbOptions(proxy, healthCheck, circuitBreaker, d, serverErrorsAreFailures);
    }
}
