package io.github.raj_diwate.lb.health;

import io.github.raj_diwate.lb.health.HealthStatus.Transition;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HealthStatusTest {

    private final HealthStatus h = new HealthStatus();

    private Transition ok() {
        return h.record(true, null, 3, 2);
    }

    private Transition bad() {
        return h.record(false, "HTTP 503", 3, 2);
    }

    @Test
    void startsHealthy() {
        assertThat(h.isHealthy()).isTrue();
    }

    @Test
    void goesDownOnlyAfterNConsecutiveFailures() {
        assertThat(bad()).isEqualTo(Transition.NONE);
        assertThat(bad()).isEqualTo(Transition.NONE);
        assertThat(bad()).isEqualTo(Transition.BECAME_UNHEALTHY);
        assertThat(h.isHealthy()).isFalse();
        assertThat(h.lastError()).isEqualTo("HTTP 503");
    }

    @Test
    void comesBackOnlyAfterMConsecutiveSuccesses() {
        bad();
        bad();
        bad();
        assertThat(ok()).isEqualTo(Transition.NONE);
        assertThat(ok()).isEqualTo(Transition.BECAME_HEALTHY);
        assertThat(h.isHealthy()).isTrue();
    }

    @Test
    void flappingProbesDoNotFlipTheState() {
        for (int i = 0; i < 20; i++) {
            bad();
            bad();
            ok(); // never 3 failures in a row
        }
        assertThat(h.isHealthy()).isTrue();

        bad();
        bad();
        bad(); // now down
        for (int i = 0; i < 20; i++) {
            ok();
            bad(); // never 2 successes in a row
        }
        assertThat(h.isHealthy()).isFalse();
    }
}
