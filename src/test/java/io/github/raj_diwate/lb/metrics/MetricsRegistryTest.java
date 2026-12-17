package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.backend.Backend;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsRegistryTest {

    @Test
    void statusClasses() {
        assertThat(MetricsRegistry.classLabel(MetricsRegistry.classIndex(204))).isEqualTo("2xx");
        assertThat(MetricsRegistry.classLabel(MetricsRegistry.classIndex(499))).isEqualTo("4xx");
        assertThat(MetricsRegistry.classLabel(MetricsRegistry.classIndex(504))).isEqualTo("5xx");
        assertThat(MetricsRegistry.classLabel(MetricsRegistry.classIndex(999))).isEqualTo("other");
    }

    @Test
    void clientDisconnectAndAbortedAreCountedSeparately() {
        MetricsRegistry m = new MetricsRegistry();
        m.onRequestStart();
        m.onRequestEnd(499, 1, false);
        m.onRequestStart();
        m.onRequestEnd(200, 1, true);

        assertThat(m.clientDisconnects()).isEqualTo(1);
        assertThat(m.abortedResponses()).isEqualTo(1);
        assertThat(m.inFlight()).isZero();
    }

    @Test
    void noCountsAreLostUnderContention() throws Exception {
        MetricsRegistry m = new MetricsRegistry();
        Backend b = new Backend("b", URI.create("http://b:1"));
        try (var pool = Executors.newFixedThreadPool(16)) {
            for (int t = 0; t < 16; t++) {
                pool.submit(() -> {
                    for (int i = 0; i < 10_000; i++) {
                        m.onRequestStart();
                        m.onUpstreamResponse(b, 200, 1_000_000);
                        m.onRequestEnd(200, 1_000_000, false);
                    }
                });
            }
        }
        assertThat(m.totalRequests()).isEqualTo(160_000);
        assertThat(m.backend("b").totalResponses()).isEqualTo(160_000);
        assertThat(m.clientLatency().histogram().count()).isEqualTo(160_000);
        assertThat(m.inFlight()).isZero();
    }
}
