package io.github.raj_diwate.lb.metrics;

import java.util.concurrent.atomic.LongAdder;

/**
 * Prometheus-style latency histogram: fixed buckets, counts only ever go up.
 *
 * <p>Why buckets and not "store every latency": a histogram is a few dozen counters no matter
 * how many requests it sees, and Prometheus can add histograms from many load balancers
 * together and compute percentiles server-side ({@code histogram_quantile}). Percentiles
 * computed inside one process can't be combined like that (the average of two p99s is not
 * a p99).
 *
 * <p>Thread safety: {@link LongAdder} instead of AtomicLong. Under heavy contention an
 * AtomicLong makes every thread fight over one cache line; a LongAdder spreads increments over
 * per-thread cells and only sums them when read. Perfect for "written constantly, read every
 * 15 seconds by a scraper".
 */
public final class LatencyHistogram {

    /** Upper bounds in seconds, the usual Prometheus defaults (1 ms .. 10 s). */
    public static final double[] BUCKETS_SECONDS = {
            0.001, 0.0025, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10};

    private static final long[] BUCKETS_NANOS = new long[BUCKETS_SECONDS.length];

    static {
        for (int i = 0; i < BUCKETS_SECONDS.length; i++) {
            BUCKETS_NANOS[i] = (long) (BUCKETS_SECONDS[i] * 1e9);
        }
    }

    /** counts[i] = observations in (bound[i-1], bound[i]]; the last slot is (10 s, +Inf). Not cumulative. */
    private final LongAdder[] counts = new LongAdder[BUCKETS_SECONDS.length + 1];
    private final LongAdder sumNanos = new LongAdder();
    private final LongAdder count = new LongAdder();

    public LatencyHistogram() {
        for (int i = 0; i < counts.length; i++) {
            counts[i] = new LongAdder();
        }
    }

    public void record(long nanos) {
        long v = Math.max(0, nanos);
        int i = 0;
        while (i < BUCKETS_NANOS.length && v > BUCKETS_NANOS[i]) {
            i++;
        }
        counts[i].increment();
        sumNanos.add(v);
        count.increment();
    }

    /**
     * Cumulative counts as Prometheus wants them: element i = observations ≤ bound i; the last
     * element is the +Inf bucket and equals {@link #count()} (give or take records racing the read).
     */
    public long[] cumulativeCounts() {
        long[] out = new long[counts.length];
        long running = 0;
        for (int i = 0; i < counts.length; i++) {
            running += counts[i].sum();
            out[i] = running;
        }
        return out;
    }

    public double sumSeconds() {
        return sumNanos.sum() / 1e9;
    }

    public long count() {
        return count.sum();
    }
}
