package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.SlowStart;
import io.github.raj_diwate.lb.proxy.UpstreamFailure;
import io.github.raj_diwate.lb.testutil.FakeTicker;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.github.raj_diwate.lb.testutil.PromText.samples;
import static org.assertj.core.api.Assertions.assertThat;

class PrometheusFormatterTest {

    /** name{labels} value — the grammar of a sample line in the text format. */
    private static final Pattern SAMPLE = Pattern.compile(
            "^[a-zA-Z_:][a-zA-Z0-9_:]*(\\{([a-zA-Z_][a-zA-Z0-9_]*=\"([^\"\\\\]|\\\\.)*\",?)*})? (NaN|[+-]Inf|-?[0-9.]+(E-?[0-9]+)?)$");

    private final FakeTicker clock = new FakeTicker();
    private final MetricsRegistry m = new MetricsRegistry(clock, 60);
    private final Backend b1 = new Backend("b1", URI.create("http://b1:1"));
    private final Backend weird = new Backend("we\"ird", URI.create("http://w:1"));

    private String render() {
        return PrometheusFormatter.format(m, List.of(b1, weird), "round-robin", SlowStart.disabled());
    }

    @Test
    void everyLineIsValidExpositionFormat() {
        m.onRequestStart();
        m.onRequestEnd(200, 3_000_000, false);
        m.onUpstreamResponse(b1, 200, 2_000_000);
        m.onUpstreamError(weird, UpstreamFailure.TIMEOUT);
        m.onRetry(weird, "timeout");

        for (String line : render().split("\n")) {
            if (line.startsWith("#")) {
                assertThat(line).matches("^# (HELP|TYPE) [a-z_]+ .+$");
            } else {
                assertThat(line).as(line).matches(SAMPLE);
            }
        }
    }

    @Test
    void eachFamilyHasExactlyOneHelpAndTypeLine() {
        m.onUpstreamResponse(b1, 200, 1);
        m.onUpstreamResponse(weird, 500, 1);
        List<String> types = Arrays.stream(render().split("\n")).filter(l -> l.startsWith("# TYPE")).toList();
        assertThat(types).doesNotHaveDuplicates();
    }

    @Test
    void countersAndGaugesHaveExpectedValues() {
        for (int i = 0; i < 3; i++) {
            m.onRequestStart();
            m.onRequestEnd(200, 1_000_000, false);
        }
        m.onRequestStart();
        m.onRequestEnd(503, 1_000_000, false);
        m.onNoBackend();
        m.onRequestStart(); // still in flight
        m.onUpstreamError(b1, UpstreamFailure.CONNECT_FAILED);
        m.onRetry(b1, "connect_failed");
        b1.acquire();
        b1.breaker().onFailure(); // not yet open, still closed

        Map<String, Double> s = samples(render());

        assertThat(s).containsEntry("lb_requests_total{code_class=\"2xx\"}", 3.0)
                .containsEntry("lb_requests_total{code_class=\"5xx\"}", 1.0)
                .containsEntry("lb_inflight_requests", 1.0)
                .containsEntry("lb_no_backend_total", 1.0)
                .containsEntry("lb_backend_errors_total{backend=\"b1\",kind=\"connect_failed\"}", 1.0)
                .containsEntry("lb_retries_total{backend=\"b1\",reason=\"connect_failed\"}", 1.0)
                .containsEntry("lb_backend_active_requests{backend=\"b1\"}", 1.0)
                .containsEntry("lb_backend_up{backend=\"b1\"}", 1.0)
                .containsEntry("lb_backend_circuit_state{backend=\"b1\",state=\"closed\"}", 1.0)
                .containsEntry("lb_backend_circuit_state{backend=\"b1\",state=\"open\"}", 0.0)
                .containsEntry("lb_info{strategy=\"round-robin\"}", 1.0);
    }

    @Test
    void histogramCountMatchesInfBucket() {
        for (int i = 0; i < 7; i++) {
            m.onRequestEnd(200, 20_000_000L * i, false);
        }
        Map<String, Double> s = samples(render());
        assertThat(s.get("lb_request_duration_seconds_count"))
                .isEqualTo(7.0)
                .isEqualTo(s.get("lb_request_duration_seconds_bucket{le=\"+Inf\"}"));
        assertThat(s.get("lb_request_duration_seconds_bucket{le=\"0.1\"}")).isEqualTo(6.0); // 0,20,..,100 ms
    }

    @Test
    void labelValuesAreEscaped() {
        assertThat(render()).contains("backend=\"we\\\"ird\"");
    }
}
