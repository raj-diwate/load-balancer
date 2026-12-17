package io.github.raj_diwate.lb.health;

import java.time.Duration;

/**
 * Per-backend circuit breaker settings.
 *
 * @param failureThreshold consecutive real-traffic failures that open the circuit
 * @param openDuration     how long the circuit stays open before trial requests are allowed
 * @param halfOpenMaxCalls trial requests allowed while half-open
 * @param successThreshold successful trials needed to close the circuit again (≤ halfOpenMaxCalls)
 */
public record CircuitBreakerSettings(
        int failureThreshold,
        Duration openDuration,
        int halfOpenMaxCalls,
        int successThreshold) {

    public CircuitBreakerSettings {
        if (failureThreshold < 1 || halfOpenMaxCalls < 1 || successThreshold < 1) {
            throw new IllegalArgumentException("circuit breaker counts must be >= 1");
        }
        if (successThreshold > halfOpenMaxCalls) {
            throw new IllegalArgumentException("successThreshold must be <= halfOpenMaxCalls, "
                    + "otherwise a half-open circuit could never close");
        }
        if (openDuration.isNegative() || openDuration.isZero()) {
            throw new IllegalArgumentException("openDuration must be positive");
        }
    }

    public static CircuitBreakerSettings defaults() {
        return new CircuitBreakerSettings(5, Duration.ofSeconds(10), 3, 2);
    }
}
