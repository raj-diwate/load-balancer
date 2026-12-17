package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.util.Ticker;

/** One latency stream recorded two ways: cumulative histogram for Prometheus, sliding window for humans. */
public final class LatencyStats {

    private final LatencyHistogram histogram = new LatencyHistogram();
    private final SlidingWindowPercentiles window;

    public LatencyStats(int windowSeconds, Ticker ticker) {
        this.window = new SlidingWindowPercentiles(windowSeconds, ticker);
    }

    public void record(long nanos) {
        histogram.record(nanos);
        window.record(nanos);
    }

    public LatencyHistogram histogram() {
        return histogram;
    }

    public SlidingWindowPercentiles.Snapshot window() {
        return window.snapshot();
    }
}
