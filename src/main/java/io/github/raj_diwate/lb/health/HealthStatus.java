package io.github.raj_diwate.lb.health;

/**
 * Result of active health checks for one backend, with hysteresis.
 *
 * <p><b>Hysteresis</b> means the switch points differ by direction: it takes N failures in a
 * row to go down and M successes in a row to come back. A single dropped probe, or a single lucky
 * one from a server that's still broken, does not flip the state. Without it, a backend on the
 * edge would "flap" in and out of rotation every few seconds.
 *
 * <p>A backend starts <i>healthy</i> (optimistic) so the load balancer serves traffic as soon as
 * it starts; if a backend is actually down, passive checks and the first probes catch it
 * within seconds. The pessimistic alternative (start unhealthy) means a full outage on every
 * LB restart until N probes have passed.
 *
 * <p>Thread safety: {@link #record} is {@code synchronized} because it updates several fields
 * together; it runs once per probe, so contention is nil. {@link #isHealthy()} is read on
 * every request and is a plain {@code volatile} read.
 */
public final class HealthStatus {

    public enum Transition { NONE, BECAME_HEALTHY, BECAME_UNHEALTHY }

    private volatile boolean healthy = true;
    private int consecutiveSuccesses;
    private int consecutiveFailures;
    private volatile String lastError;

    public boolean isHealthy() {
        return healthy;
    }

    public String lastError() {
        return lastError;
    }

    public synchronized int consecutiveFailures() {
        return consecutiveFailures;
    }

    public synchronized int consecutiveSuccesses() {
        return consecutiveSuccesses;
    }

    /**
     * Records one probe result.
     *
     * @param error null on success, otherwise a short reason ("HTTP 503", "connect refused")
     * @return whether this probe flipped the state
     */
    public synchronized Transition record(boolean success, String error, int unhealthyThreshold, int healthyThreshold) {
        if (success) {
            consecutiveSuccesses++;
            consecutiveFailures = 0;
            if (!healthy && consecutiveSuccesses >= healthyThreshold) {
                healthy = true;
                lastError = null;
                return Transition.BECAME_HEALTHY;
            }
        } else {
            consecutiveFailures++;
            consecutiveSuccesses = 0;
            lastError = error;
            if (healthy && consecutiveFailures >= unhealthyThreshold) {
                healthy = false;
                return Transition.BECAME_UNHEALTHY;
            }
        }
        return Transition.NONE;
    }
}
