package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.SlowStart;
import io.github.raj_diwate.lb.health.CircuitBreaker;
import io.github.raj_diwate.lb.proxy.UpstreamFailure;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Renders everything as Prometheus text. Naming follows Prometheus conventions: a {@code lb_}
 * prefix, {@code _total} for counters, base units (seconds), and labels for dimensions
 * instead of one metric per backend.
 *
 * <p>Gauges such as health and circuit state are read live from the {@link Backend} objects at
 * scrape time, so they can never drift from the truth.
 */
public final class PrometheusFormatter {

    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private PrometheusFormatter() {
    }

    public static String format(MetricsRegistry m, List<Backend> backends, String strategy, SlowStart slowStart) {
        PrometheusWriter w = new PrometheusWriter();

        w.family("lb_info", "gauge", "Load balancer configuration; value is always 1.")
                .sample("lb_info", 1, "strategy", strategy);
        w.family("lb_uptime_seconds", "gauge", "Seconds since the load balancer started.")
                .sample("lb_uptime_seconds", m.uptimeSeconds());

        // ---- client side ----
        w.family("lb_requests_total", "counter", "Client requests by response status class (as sent to the client).");
        for (int i = 0; i < MetricsRegistry.classCount(); i++) {
            w.sample("lb_requests_total", m.responses(i), "code_class", MetricsRegistry.classLabel(i));
        }
        w.family("lb_inflight_requests", "gauge", "Client requests currently being processed.")
                .sample("lb_inflight_requests", m.inFlight());
        w.family("lb_no_backend_total", "counter", "Requests answered 503 because no backend was eligible.")
                .sample("lb_no_backend_total", m.noBackend());
        w.family("lb_client_disconnects_total", "counter", "Clients that hung up before the response was complete (499).")
                .sample("lb_client_disconnects_total", m.clientDisconnects());
        w.family("lb_aborted_responses_total", "counter", "Responses cut off because the backend failed mid-body.")
                .sample("lb_aborted_responses_total", m.abortedResponses());
        histogram(w, "lb_request_duration_seconds",
                "Client-observed request duration, including retries and body streaming.",
                m.clientLatency().histogram());

        // ---- per backend: counters ----
        w.family("lb_backend_responses_total", "counter", "Attempts that got a response, by backend and status class.");
        for (Map.Entry<String, BackendMetrics> e : m.backends().entrySet()) {
            for (int i = 0; i < MetricsRegistry.classCount(); i++) {
                w.sample("lb_backend_responses_total", e.getValue().responses(i),
                        "backend", e.getKey(), "code_class", MetricsRegistry.classLabel(i));
            }
        }
        w.family("lb_backend_errors_total", "counter", "Attempts that failed without a response, by kind.");
        for (Map.Entry<String, BackendMetrics> e : m.backends().entrySet()) {
            for (UpstreamFailure f : UpstreamFailure.values()) {
                w.sample("lb_backend_errors_total", e.getValue().errors(f),
                        "backend", e.getKey(), "kind", f.name().toLowerCase(Locale.ROOT));
            }
        }
        w.family("lb_retries_total", "counter", "Attempts retried on another backend, by the backend that failed.");
        for (Map.Entry<String, BackendMetrics> e : m.backends().entrySet()) {
            for (Map.Entry<String, LongAdder> r : e.getValue().retriesByReason().entrySet()) {
                w.sample("lb_retries_total", r.getValue().sum(), "backend", e.getKey(), "reason", r.getKey());
            }
        }
        w.family("lb_backend_response_seconds", "histogram", "Time to response headers, per backend attempt.");
        for (Map.Entry<String, BackendMetrics> e : m.backends().entrySet()) {
            histogramSamples(w, "lb_backend_response_seconds", e.getValue().latency().histogram(), "backend", e.getKey());
        }

        // ---- per backend: live state ----
        w.family("lb_backend_active_requests", "gauge", "Requests in flight to each backend.");
        backends.forEach(b -> w.sample("lb_backend_active_requests", b.activeRequests(), "backend", b.id()));
        w.family("lb_backend_up", "gauge", "1 if active health checks consider the backend healthy.");
        backends.forEach(b -> w.sample("lb_backend_up", b.health().isHealthy() ? 1 : 0, "backend", b.id()));
        w.family("lb_backend_eligible", "gauge", "1 if the backend may receive new requests right now.");
        backends.forEach(b -> w.sample("lb_backend_eligible", b.isEligible() ? 1 : 0, "backend", b.id()));
        w.family("lb_backend_draining", "gauge", "1 if the backend is draining.");
        backends.forEach(b -> w.sample("lb_backend_draining", b.isDraining() ? 1 : 0, "backend", b.id()));
        w.family("lb_backend_circuit_state", "gauge", "Circuit breaker state, one series per state; the current one is 1.");
        for (Backend b : backends) {
            CircuitBreaker.State current = b.breaker().state();
            for (CircuitBreaker.State s : CircuitBreaker.State.values()) {
                w.sample("lb_backend_circuit_state", s == current ? 1 : 0,
                        "backend", b.id(), "state", s.name().toLowerCase(Locale.ROOT));
            }
        }
        w.family("lb_backend_weight", "gauge", "Configured weight.");
        backends.forEach(b -> w.sample("lb_backend_weight", b.weight(), "backend", b.id()));
        w.family("lb_backend_slow_start_factor", "gauge", "Traffic share factor during slow start (1 = full).");
        backends.forEach(b -> w.sample("lb_backend_slow_start_factor", slowStart.factor(b), "backend", b.id()));

        return w.toString();
    }

    private static void histogram(PrometheusWriter w, String name, String help, LatencyHistogram h) {
        w.family(name, "histogram", help);
        histogramSamples(w, name, h);
    }

    /** _bucket lines (cumulative, ending in le="+Inf"), then _sum and _count. */
    private static void histogramSamples(PrometheusWriter w, String name, LatencyHistogram h, String... labels) {
        long[] cumulative = h.cumulativeCounts();
        double[] bounds = LatencyHistogram.BUCKETS_SECONDS;
        for (int i = 0; i <= bounds.length; i++) {
            String le = i < bounds.length ? PrometheusWriter.le(bounds[i]) : "+Inf";
            w.sample(name + "_bucket", cumulative[i], append(labels, "le", le));
        }
        // _count must equal the +Inf bucket, so use the same snapshot instead of re-reading.
        w.sample(name + "_sum", h.sumSeconds(), labels);
        w.sample(name + "_count", cumulative[bounds.length], labels);
    }

    private static String[] append(String[] labels, String k, String v) {
        String[] out = new String[labels.length + 2];
        System.arraycopy(labels, 0, out, 0, labels.length);
        out[labels.length] = k;
        out[labels.length + 1] = v;
        return out;
    }
}
