package io.github.raj_diwate.lb.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class DrainingTest {

    private final Backend b = new Backend("b", URI.create("http://b:1"));

    @Test
    void idleBackendDrainsImmediately() {
        assertThat(b.startDraining()).isDone();
        assertThat(b.isDraining()).isTrue();
        assertThat(b.isEligible()).isFalse();
    }

    @Test
    void drainCompletesWhenLastInFlightRequestFinishes() {
        assertThat(b.tryAcquire()).isTrue();
        assertThat(b.tryAcquire()).isTrue();

        CompletableFuture<Void> drained = b.startDraining();
        assertThat(drained).isNotDone();
        assertThat(b.tryAcquire()).isFalse(); // no new requests

        b.release();
        assertThat(drained).isNotDone();
        b.release();
        assertThat(drained).isDone();
    }

    @Test
    void undrainPutsItBackAndANewDrainGetsAFreshFuture() {
        CompletableFuture<Void> first = b.startDraining();
        b.stopDraining();
        assertThat(b.isEligible()).isTrue();
        assertThat(b.tryAcquire()).isTrue();

        CompletableFuture<Void> second = b.startDraining();
        assertThat(second).isNotSameAs(first).isNotDone();
        b.release();
        assertThat(second).isDone();
    }

    /**
     * The race tryAcquire is built for: many threads acquiring while drain starts. Once the
     * drain future completes, no thread may be holding a slot.
     */
    @Test
    void drainNeverCompletesWhileARequestHoldsASlot() throws Exception {
        for (int round = 0; round < 200; round++) {
            Backend x = new Backend("x", URI.create("http://x:1"));
            AtomicBoolean stop = new AtomicBoolean();
            AtomicInteger violations = new AtomicInteger();
            // AtomicReference, not an array slot: workers must see the future the moment it's set.
            AtomicReference<CompletableFuture<Void>> drained = new AtomicReference<>();

            try (var pool = Executors.newFixedThreadPool(8)) {
                for (int t = 0; t < 8; t++) {
                    pool.submit(() -> {
                        while (!stop.get()) {
                            if (x.tryAcquire()) {
                                CompletableFuture<Void> d = drained.get();
                                if (d != null && d.isDone()) {
                                    violations.incrementAndGet();
                                }
                                Thread.onSpinWait();
                                x.release();
                            }
                        }
                    });
                }
                Thread.sleep(2);
                drained.set(x.startDraining());
                drained.get().get(5, TimeUnit.SECONDS);
                Thread.sleep(2);
                stop.set(true);
            }

            assertThat(violations.get()).as("round %d", round).isZero();
            assertThat(x.activeRequests()).isZero();
        }
    }
}
