package io.github.raj_diwate.lb.backend;

import io.github.raj_diwate.lb.util.Ticker;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Slow start: a backend that just recovered gets a small share of traffic that grows linearly
 * to its full share over {@code duration}.
 *
 * <p><b>Why:</b> a server that just restarted has cold caches, an un-JITted JVM and an empty
 * connection pool. Least-connections makes this worse: the recovered server has 0 active
 * requests, so it would receive <i>every</i> new request at once and fall over again.
 *
 * <p><b>How:</b> the ramp factor goes from {@code MIN_FACTOR} to 1.0. After the strategy picks a
 * backend, the selector keeps the pick with probability = factor, otherwise it asks the strategy
 * again without that backend. Working <i>after</i> the strategy means it works for every
 * strategy, weighted or not, without touching their code.
 */
public final class SlowStart {

    /** Share of normal traffic a backend gets the instant it recovers. */
    static final double MIN_FACTOR = 0.1;

    private final long durationNanos;
    private final Ticker ticker;

    public SlowStart(Duration duration, Ticker ticker) {
        if (duration.isNegative()) {
            throw new IllegalArgumentException("slow start duration must be >= 0");
        }
        this.durationNanos = duration.toNanos();
        this.ticker = ticker;
    }

    public static SlowStart disabled() {
        return new SlowStart(Duration.ZERO, Ticker.SYSTEM);
    }

    /** 1.0 = full traffic; less than 1.0 while ramping up. */
    public double factor(Backend backend) {
        long recoveredAt = backend.recoveredAtNanos();
        if (durationNanos == 0 || recoveredAt == Backend.NEVER) {
            return 1.0;
        }
        long elapsed = ticker.nanos() - recoveredAt;
        if (elapsed >= durationNanos) {
            return 1.0;
        }
        double progress = Math.max(0, elapsed) / (double) durationNanos;
        return MIN_FACTOR + (1 - MIN_FACTOR) * progress;
    }

    public boolean isRampingUp(Backend backend) {
        return factor(backend) < 1.0;
    }

    /** Should this pick be turned down in favour of another backend? */
    public boolean shouldSkip(Backend backend) {
        double f = factor(backend);
        return f < 1.0 && ThreadLocalRandom.current().nextDouble() >= f;
    }
}
