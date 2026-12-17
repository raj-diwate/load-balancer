package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.util.Ticker;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * p50/p95/p99 over the last {@code windowSeconds}, for humans looking at /admin/status.
 *
 * <p><b>Design:</b> a ring of one-second slots. Each slot holds a fine-grained histogram with
 * logarithmic buckets that are 5% apart, covering 1 µs to ~60 s in a few hundred counters.
 * Recording finds the slot for the current second (clearing it if it last held data from
 * a minute ago) and increments one counter. A query merges the slots that are still inside
 * the window and walks the buckets to the requested rank.
 *
 * <ul>
 *   <li>Memory and cost per record are constant, no matter the traffic: no list of samples.</li>
 *   <li>Accuracy: within ~2.5% of the true value (half a bucket width), which is plenty for
 *       "p99 is 180 ms".</li>
 *   <li>Old data expires a second at a time, so a spike from 5 minutes ago no longer
 *       pollutes today's p99. Cumulative-since-start percentiles would hide a current incident
 *       under hours of good traffic.</li>
 * </ul>
 *
 * <p>Thread safety: counters are atomic. Clearing a stale slot happens under that slot's lock,
 * once per second per slot. A record that races exactly with the clear can be lost; one sample
 * out of thousands per second is an acceptable price for a lock-free hot path.
 */
public final class SlidingWindowPercentiles {

    static final double GROWTH = 1.05;
    private static final double LOG_GROWTH = Math.log(GROWTH);
    private static final long MIN_NANOS = 1_000;               // 1 µs
    static final int BUCKETS = (int) Math.ceil(Math.log(60e9 / MIN_NANOS) / LOG_GROWTH) + 1;

    private static final class Slot {
        volatile long second = Long.MIN_VALUE;
        final AtomicLongArray counts = new AtomicLongArray(BUCKETS);
        final AtomicLong sumNanos = new AtomicLong();
        final AtomicLong count = new AtomicLong();
    }

    /** Merged view of the window. Latencies in milliseconds; NaN when there is no data. */
    public record Snapshot(long count, double avgMs, double p50Ms, double p95Ms, double p99Ms, double maxMs) {
    }

    private final Slot[] slots;
    private final int windowSeconds;
    private final Ticker ticker;

    public SlidingWindowPercentiles(int windowSeconds, Ticker ticker) {
        this.windowSeconds = windowSeconds;
        this.ticker = ticker;
        this.slots = new Slot[windowSeconds];
        for (int i = 0; i < windowSeconds; i++) {
            slots[i] = new Slot();
        }
    }

    public void record(long nanos) {
        long now = currentSecond();
        Slot slot = slots[(int) Math.floorMod(now, (long) windowSeconds)];
        if (slot.second != now) {
            synchronized (slot) {
                if (slot.second != now) { // double-checked: only one thread clears
                    for (int i = 0; i < BUCKETS; i++) {
                        slot.counts.set(i, 0);
                    }
                    slot.sumNanos.set(0);
                    slot.count.set(0);
                    slot.second = now;
                }
            }
        }
        slot.counts.incrementAndGet(bucketOf(nanos));
        slot.sumNanos.addAndGet(Math.max(0, nanos));
        slot.count.incrementAndGet();
    }

    public Snapshot snapshot() {
        long now = currentSecond();
        long[] merged = new long[BUCKETS];
        long total = 0;
        long sum = 0;
        for (Slot slot : slots) {
            long s = slot.second;
            if (s > now - windowSeconds && s <= now) {
                for (int i = 0; i < BUCKETS; i++) {
                    merged[i] += slot.counts.get(i);
                }
                total += slot.count.get();
                sum += slot.sumNanos.get();
            }
        }
        long inBuckets = 0;
        for (long c : merged) {
            inBuckets += c;
        }
        if (inBuckets == 0) {
            return new Snapshot(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }
        return new Snapshot(total, sum / 1e6 / Math.max(1, total),
                quantile(merged, inBuckets, 0.50), quantile(merged, inBuckets, 0.95),
                quantile(merged, inBuckets, 0.99), quantile(merged, inBuckets, 1.0));
    }

    private static double quantile(long[] counts, long total, double q) {
        long rank = Math.max(1, (long) Math.ceil(q * total));
        long seen = 0;
        for (int i = 0; i < counts.length; i++) {
            seen += counts[i];
            if (seen >= rank) {
                return representativeNanos(i) / 1e6;
            }
        }
        return representativeNanos(counts.length - 1) / 1e6;
    }

    static int bucketOf(long nanos) {
        if (nanos <= MIN_NANOS) {
            return 0;
        }
        int i = (int) (Math.log((double) nanos / MIN_NANOS) / LOG_GROWTH);
        return Math.min(i, BUCKETS - 1);
    }

    /** Geometric middle of the bucket: halves the worst-case error. */
    static double representativeNanos(int bucket) {
        return MIN_NANOS * Math.pow(GROWTH, bucket + 0.5);
    }

    private long currentSecond() {
        return Math.floorDiv(ticker.nanos(), 1_000_000_000L);
    }
}
