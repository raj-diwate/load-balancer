package io.github.raj_diwate.lb.metrics;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class LatencyHistogramTest {

    private static long ms(double v) {
        return (long) (v * 1_000_000);
    }

    @Test
    void bucketsAreCumulativeAndEndWithInf() {
        LatencyHistogram h = new LatencyHistogram();
        h.record(ms(0.5));   // ≤ 1 ms
        h.record(ms(3));     // ≤ 5 ms
        h.record(ms(3));
        h.record(ms(20_000)); // beyond 10 s → only +Inf

        long[] c = h.cumulativeCounts();
        assertThat(c[0]).isEqualTo(1);                 // le=0.001
        assertThat(c[1]).isEqualTo(1);                 // le=0.0025
        assertThat(c[2]).isEqualTo(3);                 // le=0.005
        assertThat(c[c.length - 2]).isEqualTo(3);      // le=10
        assertThat(c[c.length - 1]).isEqualTo(4);      // +Inf
        assertThat(h.count()).isEqualTo(4);
        assertThat(h.sumSeconds()).isCloseTo(20.0065, within(1e-9));
    }

    @Test
    void valueOnABoundaryFallsInThatBucket() {
        LatencyHistogram h = new LatencyHistogram();
        h.record(ms(1)); // exactly 1 ms: Prometheus buckets are "less than or equal"
        assertThat(h.cumulativeCounts()[0]).isEqualTo(1);
    }
}
