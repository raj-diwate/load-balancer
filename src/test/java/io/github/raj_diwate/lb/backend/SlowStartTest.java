package io.github.raj_diwate.lb.backend;

import io.github.raj_diwate.lb.health.CircuitBreakerSettings;
import io.github.raj_diwate.lb.testutil.FakeTicker;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class SlowStartTest {

    private final FakeTicker clock = new FakeTicker();
    private final SlowStart slowStart = new SlowStart(Duration.ofSeconds(30), clock);
    private final Backend backend = new Backend("b", URI.create("http://b:1"), 1, CircuitBreakerSettings.defaults(), clock);

    @Test
    void neverRecoveredMeansFullTraffic() {
        assertThat(slowStart.factor(backend)).isEqualTo(1.0);
        assertThat(slowStart.isRampingUp(backend)).isFalse();
    }

    @Test
    void rampsLinearlyFromTenPercentToFull() {
        backend.markRecovered();
        assertThat(slowStart.factor(backend)).isCloseTo(0.10, within(1e-9));

        clock.advance(Duration.ofSeconds(15));
        assertThat(slowStart.factor(backend)).isCloseTo(0.55, within(1e-9));

        clock.advance(Duration.ofSeconds(15));
        assertThat(slowStart.factor(backend)).isEqualTo(1.0);
        assertThat(slowStart.shouldSkip(backend)).isFalse();
    }

    @Test
    void skipRateMatchesFactor() {
        backend.markRecovered(); // factor 0.1 → skip ~90%
        int skipped = 0;
        for (int i = 0; i < 10_000; i++) {
            if (slowStart.shouldSkip(backend)) {
                skipped++;
            }
        }
        assertThat(skipped).isBetween(8_700, 9_300);
    }

    @Test
    void disabledNeverRamps() {
        backend.markRecovered();
        assertThat(SlowStart.disabled().factor(backend)).isEqualTo(1.0);
    }
}
