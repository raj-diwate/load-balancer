package io.github.raj_diwate.lb.metrics;

import io.github.raj_diwate.lb.testutil.FakeTicker;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class SlidingWindowPercentilesTest {

    private final FakeTicker clock = new FakeTicker();
    private final SlidingWindowPercentiles w = new SlidingWindowPercentiles(60, clock);

    private void recordMs(double ms) {
        w.record((long) (ms * 1_000_000));
    }

    @Test
    void percentilesOfAUniformDistribution() {
        for (int i = 1; i <= 1000; i++) {
            recordMs(i);
        }

        SlidingWindowPercentiles.Snapshot s = w.snapshot();
        assertThat(s.count()).isEqualTo(1000);
        assertThat(s.avgMs()).isCloseTo(500.5, within(0.01));   // exact: from the real sum
        assertThat(s.p50Ms()).isCloseTo(500, within(500 * 0.03)); // buckets: within ~2.5%
        assertThat(s.p95Ms()).isCloseTo(950, within(950 * 0.03));
        assertThat(s.p99Ms()).isCloseTo(990, within(990 * 0.03));
        assertThat(s.maxMs()).isCloseTo(1000, within(1000 * 0.03));
    }

    @Test
    void p99SeesTheSlowTail() {
        for (int i = 0; i < 980; i++) {
            recordMs(5);
        }
        for (int i = 0; i < 20; i++) {
            recordMs(800); // 2% of requests are very slow
        }

        SlidingWindowPercentiles.Snapshot s = w.snapshot();
        assertThat(s.p50Ms()).isCloseTo(5, within(0.2));
        assertThat(s.p95Ms()).isCloseTo(5, within(0.2));
        assertThat(s.p99Ms()).isCloseTo(800, within(800 * 0.03)); // the average (~21 ms) hides this
    }

    @Test
    void oldDataExpiresSecondBySecond() {
        for (int i = 0; i < 100; i++) {
            recordMs(500); // a slow spike
        }
        clock.advance(Duration.ofSeconds(30));
        for (int i = 0; i < 100; i++) {
            recordMs(10);
        }
        assertThat(w.snapshot().count()).isEqualTo(200);

        clock.advance(Duration.ofSeconds(31)); // spike is now 61 s old
        SlidingWindowPercentiles.Snapshot s = w.snapshot();
        assertThat(s.count()).isEqualTo(100);
        assertThat(s.p99Ms()).isCloseTo(10, within(0.3));

        clock.advance(Duration.ofSeconds(60));
        assertThat(w.snapshot().count()).isZero();
        assertThat(w.snapshot().p50Ms()).isNaN();
    }

    @Test
    void slotIsReusedCleanlyAfterAFullLap() {
        recordMs(1000);
        clock.advance(Duration.ofSeconds(60)); // same slot index, a minute later
        recordMs(1);

        SlidingWindowPercentiles.Snapshot s = w.snapshot();
        assertThat(s.count()).isEqualTo(1);
        assertThat(s.maxMs()).isLessThan(2);
    }

    @Test
    void bucketErrorIsBelowThreePercentAcrossTheRange() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < 10_000; i++) {
            long nanos = (long) Math.pow(10, 4 + r.nextDouble() * 6); // 10 µs .. 10 s
            double rep = SlidingWindowPercentiles.representativeNanos(SlidingWindowPercentiles.bucketOf(nanos));
            assertThat(Math.abs(rep - nanos) / nanos).isLessThan(0.03);
        }
    }
}
