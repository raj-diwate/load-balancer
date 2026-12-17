package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.proxy.UpstreamFailure;
import io.github.raj_diwate.lb.util.Ticker;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Counters and latency for one backend. Gauges (health, circuit, in-flight) are read live from the Backend. */
public final class BackendMetrics {

    private final LongAdder[] responsesByClass = MetricsRegistry.newClassCounters();
    private final Map<UpstreamFailure, LongAdder> errors = new EnumMap<>(UpstreamFailure.class);
    private final Map<String, LongAdder> retriesByReason = new ConcurrentHashMap<>();
    private final LatencyStats latency;

    BackendMetrics(int windowSeconds, Ticker ticker) {
        for (UpstreamFailure f : UpstreamFailure.values()) {
            errors.put(f, new LongAdder()); // pre-filled, then read-only map: safe without locks
        }
        this.latency = new LatencyStats(windowSeconds, ticker);
    }

    void onResponse(int status, long nanos) {
        responsesByClass[MetricsRegistry.classIndex(status)].increment();
        latency.record(nanos);
    }

    void onError(UpstreamFailure f) {
        errors.get(f).increment();
    }

    void onRetry(String reason) {
        retriesByReason.computeIfAbsent(reason, k -> new LongAdder()).increment();
    }

    public long responses(int classIndex) {
        return responsesByClass[classIndex].sum();
    }

    public long totalResponses() {
        long t = 0;
        for (LongAdder a : responsesByClass) {
            t += a.sum();
        }
        return t;
    }

    public long errors(UpstreamFailure f) {
        return errors.get(f).sum();
    }

    public long totalErrors() {
        return errors.values().stream().mapToLong(LongAdder::sum).sum();
    }

    public Map<String, LongAdder> retriesByReason() {
        return retriesByReason;
    }

    public long totalRetries() {
        return retriesByReason.values().stream().mapToLong(LongAdder::sum).sum();
    }

    public LatencyStats latency() {
        return latency;
    }
}
