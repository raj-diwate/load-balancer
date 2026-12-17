package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.SlowStart;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the /admin/status document: a human-friendly snapshot of the whole load balancer.
 * Plain maps keep field order stable and let Jackson serialise them with no annotations.
 */
public final class StatusReport {

    private StatusReport() {
    }

    public static Map<String, Object> build(MetricsRegistry m, List<Backend> backends, String strategy,
                                            SlowStart slowStart) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("uptimeSeconds", round(m.uptimeSeconds()));
        root.put("strategy", strategy);
        root.put("healthyBackends", backends.stream().filter(Backend::isEligible).count());
        root.put("totalBackends", backends.size());

        Map<String, Object> requests = new LinkedHashMap<>();
        requests.put("total", m.totalRequests());
        requests.put("inFlight", m.inFlight());
        Map<String, Long> byClass = new LinkedHashMap<>();
        for (int i = 0; i < MetricsRegistry.classCount(); i++) {
            byClass.put(MetricsRegistry.classLabel(i), m.responses(i));
        }
        requests.put("byStatusClass", byClass);
        requests.put("retries", m.totalRetries());
        requests.put("noBackendAvailable", m.noBackend());
        requests.put("clientDisconnects", m.clientDisconnects());
        requests.put("abortedResponses", m.abortedResponses());
        root.put("requests", requests);

        root.put("latencyMs", latency(m.clientLatency().window(), m.windowSeconds()));

        List<Map<String, Object>> list = new ArrayList<>();
        for (Backend b : backends) {
            BackendMetrics bm = m.backend(b.id());
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", b.id());
            e.put("url", b.baseUri().toString());
            e.put("weight", b.weight());
            e.put("eligible", b.isEligible());
            e.put("healthy", b.health().isHealthy());
            if (b.health().lastError() != null) {
                e.put("lastHealthError", b.health().lastError());
            }
            e.put("circuit", b.breaker().state().name());
            e.put("draining", b.isDraining());
            e.put("activeRequests", b.activeRequests());
            e.put("slowStartFactor", round(slowStart.factor(b)));
            e.put("responses", bm.totalResponses());
            Map<String, Long> errors = new LinkedHashMap<>();
            for (var f : io.github.raj_diwate.lb.proxy.UpstreamFailure.values()) {
                errors.put(f.name().toLowerCase(), bm.errors(f));
            }
            e.put("errors", errors);
            e.put("retriesFromHere", bm.totalRetries());
            e.put("latencyMs", latency(bm.latency().window(), m.windowSeconds()));
            list.add(e);
        }
        root.put("backends", list);
        return root;
    }

    private static Map<String, Object> latency(SlidingWindowPercentiles.Snapshot s, int windowSeconds) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("window", windowSeconds + "s");
        l.put("count", s.count());
        l.put("avg", round(s.avgMs()));
        l.put("p50", round(s.p50Ms()));
        l.put("p95", round(s.p95Ms()));
        l.put("p99", round(s.p99Ms()));
        l.put("max", round(s.maxMs()));
        return l;
    }

    /** Two decimals; NaN (no data) becomes null, which is valid JSON unlike NaN. */
    private static Double round(double v) {
        return Double.isNaN(v) ? null : Math.round(v * 100) / 100.0;
    }
}
