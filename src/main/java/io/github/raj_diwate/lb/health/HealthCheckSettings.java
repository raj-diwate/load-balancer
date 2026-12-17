package io.github.raj_diwate.lb.health;

import java.time.Duration;

/**
 * Active health check settings.
 *
 * @param enabled            false turns active checks off (passive checks still run)
 * @param path               probed with GET; any 2xx means healthy
 * @param interval           delay between the end of one round and the start of the next
 * @param timeout            per-probe timeout; must be shorter than the interval
 * @param unhealthyThreshold consecutive failed probes before a backend is taken out (N)
 * @param healthyThreshold   consecutive successful probes before it is put back (M)
 */
public record HealthCheckSettings(
        boolean enabled,
        String path,
        Duration interval,
        Duration timeout,
        int unhealthyThreshold,
        int healthyThreshold) {

    public HealthCheckSettings {
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("health check path must start with '/': " + path);
        }
        if (unhealthyThreshold < 1 || healthyThreshold < 1) {
            throw new IllegalArgumentException("health thresholds must be >= 1");
        }
        if (enabled && (interval.isNegative() || interval.isZero() || timeout.compareTo(interval) >= 0)) {
            throw new IllegalArgumentException("health check timeout must be positive and shorter than the interval");
        }
    }

    public static HealthCheckSettings defaults() {
        return new HealthCheckSettings(true, "/health", Duration.ofSeconds(2), Duration.ofSeconds(1), 3, 2);
    }

    public static HealthCheckSettings disabled() {
        return new HealthCheckSettings(false, "/health", Duration.ofSeconds(2), Duration.ofSeconds(1), 3, 2);
    }
}
