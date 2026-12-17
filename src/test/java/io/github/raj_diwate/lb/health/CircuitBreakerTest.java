package io.github.raj_diwate.lb.health;

import io.github.raj_diwate.lb.health.CircuitBreaker.State;
import io.github.raj_diwate.lb.testutil.FakeTicker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class CircuitBreakerTest {

    private final FakeTicker clock = new FakeTicker();
    private final List<String> transitions = new CopyOnWriteArrayList<>();
    // 3 failures to open, 10 s open, 2 trial calls, 2 successes to close
    private final CircuitBreakerSettings settings = new CircuitBreakerSettings(3, Duration.ofSeconds(10), 2, 2);
    private CircuitBreaker cb;

    @BeforeEach
    void setUp() {
        cb = new CircuitBreaker(settings, clock, (from, to) -> transitions.add(from + "->" + to));
    }

    private void fail(int n) {
        for (int i = 0; i < n; i++) {
            cb.onFailure();
        }
    }

    @Test
    void startsClosedAndAllowsEverything() {
        assertThat(cb.state()).isEqualTo(State.CLOSED);
        assertThat(cb.isAvailable()).isTrue();
        assertThat(cb.tryAcquirePermission()).isTrue();
    }

    @Test
    void opensAfterConsecutiveFailures() {
        fail(2);
        assertThat(cb.state()).isEqualTo(State.CLOSED);

        cb.onFailure();

        assertThat(cb.state()).isEqualTo(State.OPEN);
        assertThat(cb.isAvailable()).isFalse();
        assertThat(cb.tryAcquirePermission()).isFalse();
        assertThat(transitions).containsExactly("CLOSED->OPEN");
    }

    @Test
    void aSuccessResetsTheFailureCount() {
        fail(2);
        cb.onSuccess();
        fail(2);

        assertThat(cb.state()).isEqualTo(State.CLOSED); // never 3 in a row
    }

    @Test
    void staysOpenUntilTheOpenDurationPasses() {
        fail(3);

        clock.advance(Duration.ofSeconds(9));
        assertThat(cb.isAvailable()).isFalse();
        assertThat(cb.tryAcquirePermission()).isFalse();

        clock.advance(Duration.ofSeconds(1));
        assertThat(cb.isAvailable()).isTrue();
        assertThat(cb.tryAcquirePermission()).isTrue();
        assertThat(cb.state()).isEqualTo(State.HALF_OPEN);
    }

    @Test
    void halfOpenAdmitsOnlyLimitedTrials() {
        fail(3);
        clock.advance(Duration.ofSeconds(10));

        assertThat(cb.tryAcquirePermission()).isTrue();  // trial 1 (moves to HALF_OPEN)
        assertThat(cb.tryAcquirePermission()).isTrue();  // trial 2
        assertThat(cb.tryAcquirePermission()).isFalse(); // no more slots
        assertThat(cb.isAvailable()).isFalse();
    }

    @Test
    void enoughSuccessfulTrialsCloseTheCircuit() {
        fail(3);
        clock.advance(Duration.ofSeconds(10));
        cb.tryAcquirePermission();
        cb.tryAcquirePermission();

        cb.onSuccess();
        assertThat(cb.state()).isEqualTo(State.HALF_OPEN);
        cb.onSuccess();

        assertThat(cb.state()).isEqualTo(State.CLOSED);
        assertThat(transitions).containsExactly("CLOSED->OPEN", "OPEN->HALF_OPEN", "HALF_OPEN->CLOSED");
    }

    @Test
    void aFailedTrialReopensAndRestartsTheTimer() {
        fail(3);
        clock.advance(Duration.ofSeconds(10));
        cb.tryAcquirePermission();

        cb.onFailure();

        assertThat(cb.state()).isEqualTo(State.OPEN);
        clock.advance(Duration.ofSeconds(5));
        assertThat(cb.tryAcquirePermission()).isFalse(); // timer restarted at the trial failure
        clock.advance(Duration.ofSeconds(5));
        assertThat(cb.tryAcquirePermission()).isTrue();
    }

    @Test
    void lateResultsWhileOpenAreIgnored() {
        fail(3);
        cb.onSuccess(); // a slow request sent before the circuit opened finally returns

        assertThat(cb.state()).isEqualTo(State.OPEN);
    }

    @Test
    void unreportedTrialsDoNotLeaveTheCircuitStuck() {
        fail(3);
        clock.advance(Duration.ofSeconds(10));
        cb.tryAcquirePermission();
        cb.tryAcquirePermission(); // both trials vanish (client hung up), no outcome reported
        assertThat(cb.tryAcquirePermission()).isFalse();

        clock.advance(Duration.ofSeconds(10));

        assertThat(cb.tryAcquirePermission()).isTrue(); // new batch of trials
    }

    @Test
    void resetForcesClosed() {
        fail(3);
        cb.reset();
        assertThat(cb.state()).isEqualTo(State.CLOSED);
        assertThat(cb.consecutiveFailures()).isZero();
    }

    /** 100 threads race for 2 half-open trial slots: exactly 2 win. */
    @Test
    void halfOpenSlotsAreExactUnderContention() throws Exception {
        fail(3);
        clock.advance(Duration.ofSeconds(10));
        AtomicInteger granted = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(100)) {
            for (int i = 0; i < 100; i++) {
                pool.submit(() -> {
                    go.await();
                    if (cb.tryAcquirePermission()) {
                        granted.incrementAndGet();
                    }
                    return null;
                });
            }
            go.countDown();
        }

        assertThat(granted.get()).isEqualTo(2);
        assertThat(transitions).containsExactly("CLOSED->OPEN", "OPEN->HALF_OPEN"); // one transition, not many
    }

    /** Many threads reporting failures at once: the circuit opens exactly once. */
    @Test
    void concurrentFailuresOpenExactlyOnce() throws Exception {
        try (var pool = Executors.newFixedThreadPool(50)) {
            for (int i = 0; i < 1000; i++) {
                pool.submit(cb::onFailure);
            }
        }
        assertThat(transitions).containsExactly("CLOSED->OPEN");
    }
}
