package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.ProxyMetrics;
import io.github.raj_diwate.lb.proxy.UpstreamFailure;
import io.github.raj_diwate.lb.util.Ticker;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * All counters, in memory. Written on every request (lock-free), read by /metrics and
 * /admin/status.
 *
 * <p>Two views of latency, on purpose:
 * <ul>
 *   <li><b>client latency</b>: what users feel. From request arrival to the last response
 *       byte, including retries and body streaming.</li>
 *   <li><b>backend latency</b>: per backend, time to response headers for each attempt. This
 *       is what tells you <i>which</i> server is slow.</li>
 * </ul>
 */
public final class MetricsRegistry implements ProxyMetrics {

    static final String[] CLASS_LABELS = {"1xx", "2xx", "3xx", "4xx", "5xx", "other"};

    private final Ticker ticker;
    private final int windowSeconds;
    private final long startNanos;

    private final LongAdder[] responsesByClass = newClassCounters();
    private final LongAdder clientDisconnects = new LongAdder();
    private final LongAdder abortedResponses = new LongAdder();
    private final LongAdder noBackend = new LongAdder();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final LatencyStats clientLatency;
    private final Map<String, BackendMetrics> backends = new ConcurrentHashMap<>();

    public MetricsRegistry(Ticker ticker, int windowSeconds) {
        this.ticker = ticker;
        this.windowSeconds = windowSeconds;
        this.startNanos = ticker.nanos();
        this.clientLatency = new LatencyStats(windowSeconds, ticker);
    }

    public MetricsRegistry() {
        this(Ticker.SYSTEM, 60);
    }

    // ---- ProxyMetrics: called from request threads ----

    @Override
    public void onRequestStart() {
        inFlight.incrementAndGet();
    }

    @Override
    public void onRequestEnd(int status, long nanos, boolean aborted) {
        inFlight.decrementAndGet();
        responsesByClass[classIndex(status)].increment();
        clientLatency.record(nanos);
        if (status == 499) {
            clientDisconnects.increment();
        }
        if (aborted) {
            abortedResponses.increment();
        }
    }

    @Override
    public void onUpstreamResponse(Backend backend, int status, long nanos) {
        backend(backend.id()).onResponse(status, nanos);
    }

    @Override
    public void onUpstreamError(Backend backend, UpstreamFailure failure) {
        backend(backend.id()).onError(failure);
    }

    @Override
    public void onRetry(Backend failed, String reason) {
        backend(failed.id()).onRetry(reason);
    }

    @Override
    public void onNoBackend() {
        noBackend.increment();
    }

    // ---- reads ----

    /** Per-backend metrics, created on first use. Kept after a backend is removed so counters don't vanish. */
    public BackendMetrics backend(String id) {
        return backends.computeIfAbsent(id, k -> new BackendMetrics(windowSeconds, ticker));
    }

    public Map<String, BackendMetrics> backends() {
        return backends;
    }

    public long responses(int classIndex) {
        return responsesByClass[classIndex].sum();
    }

    public long totalRequests() {
        long t = 0;
        for (LongAdder a : responsesByClass) {
            t += a.sum();
        }
        return t;
    }

    public long clientDisconnects() {
        return clientDisconnects.sum();
    }

    public long abortedResponses() {
        return abortedResponses.sum();
    }

    public long noBackend() {
        return noBackend.sum();
    }

    public int inFlight() {
        return inFlight.get();
    }

    public LatencyStats clientLatency() {
        return clientLatency;
    }

    public long totalRetries() {
        return backends.values().stream().mapToLong(BackendMetrics::totalRetries).sum();
    }

    public double uptimeSeconds() {
        return (ticker.nanos() - startNanos) / 1e9;
    }

    public int windowSeconds() {
        return windowSeconds;
    }

    // ---- helpers ----

    static LongAdder[] newClassCounters() {
        LongAdder[] a = new LongAdder[CLASS_LABELS.length];
        for (int i = 0; i < a.length; i++) {
            a[i] = new LongAdder();
        }
        return a;
    }

    /** 200 → index of "2xx"; anything outside 100..599 → "other". */
    public static int classIndex(int status) {
        int c = status / 100;
        return c >= 1 && c <= 5 ? c - 1 : CLASS_LABELS.length - 1;
    }

    public static String classLabel(int index) {
        return CLASS_LABELS[index];
    }

    public static int classCount() {
        return CLASS_LABELS.length;
    }
}
