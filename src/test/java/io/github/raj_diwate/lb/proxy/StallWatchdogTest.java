package io.github.raj_diwate.lb.proxy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class StallWatchdogTest {

    /**
     * Behaves like a socket stream with a silent peer: read() blocks until data arrives or the
     * stream is closed from another thread, then throws. (PipedInputStream can't stand in here:
     * its read() ignores a close by the reader and keeps waiting.)
     */
    static final class SilentPeerStream extends InputStream {
        private final java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
        private int pending = 1; // one byte available, then silence

        @Override
        public int read() throws IOException {
            synchronized (this) {
                if (pending > 0) {
                    pending--;
                    return 1;
                }
            }
            try {
                closed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IOException("closed");
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }

    private final StallWatchdog watchdog = new StallWatchdog();

    @AfterEach
    void tearDown() {
        watchdog.close();
    }

    @Test
    void stalledStreamIsCutOffAfterIdleTimeout() throws Exception {
        InputStream in = watchdog.watch(new SilentPeerStream(), Duration.ofMillis(200));
        assertThat(in.read()).isEqualTo(1);

        long start = System.nanoTime();
        assertThatThrownBy(in::read).isInstanceOf(StallWatchdog.StallTimeoutException.class);
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(ms).isBetween(150L, 1_000L);
        assertThat(watchdog.watchedCount()).isZero();
    }

    @Test
    void slowButSteadyStreamIsNotCutOff() throws Exception {
        PipedOutputStream writer = new PipedOutputStream();
        InputStream in = watchdog.watch(new PipedInputStream(writer), Duration.ofMillis(200));
        Thread.ofVirtual().start(() -> {
            try {
                for (int i = 0; i < 10; i++) { // 1 s in total, but never idle for 200 ms
                    writer.write(i);
                    writer.flush();
                    Thread.sleep(80);
                }
                writer.close();
            } catch (Exception ignored) {
                // test fails below if this breaks
            }
        });

        assertThat(in.readAllBytes()).hasSize(10);
    }

    @Test
    void closedStreamsAreUnregistered() throws Exception {
        InputStream in = watchdog.watch(InputStream.nullInputStream(), Duration.ofSeconds(5));
        assertThat(watchdog.watchedCount()).isEqualTo(1);
        in.close();
        assertThat(watchdog.watchedCount()).isZero();
    }
}
