package io.github.raj_diwate.lb.proxy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Enforces an <i>idle</i> timeout on response bodies.
 *
 * <p>{@code HttpRequest.timeout()} only covers the wait for response <i>headers</i>. A backend
 * that sends headers and then stalls halfway through the body would otherwise pin a request
 * (and the client) forever.
 *
 * <p>Design: one watchdog thread for the whole process, not one timer per request. Every
 * watched stream records when it last made progress; every {@code TICK} the watchdog closes
 * streams that have been idle too long. Closing the stream from the watchdog thread makes
 * the blocked {@code read()} on the request thread throw, which is the only portable way to
 * interrupt blocking stream I/O. It's an idle timeout (time since the last byte), not a total
 * timeout, so a large download that keeps flowing is never cut off.
 */
public final class StallWatchdog implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(StallWatchdog.class);
    private static final long TICK_MS = 50;

    private final Set<Watched> watched = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService scheduler;

    public StallWatchdog() {
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("stall-watchdog").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::sweep, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    /** Wraps {@code in}; if no byte arrives for {@code idle}, reads fail with {@link StallTimeoutException}. */
    public InputStream watch(InputStream in, Duration idle) {
        Watched w = new Watched(in, idle.toNanos());
        watched.add(w);
        return w;
    }

    private void sweep() {
        long now = System.nanoTime();
        for (Watched w : watched) {
            if (now - w.lastProgress > w.idleNanos) {
                w.stalled = true;
                watched.remove(w);
                try {
                    w.closeQuietly();
                } catch (RuntimeException e) {
                    log.debug("Error closing stalled stream", e);
                }
            }
        }
    }

    int watchedCount() {
        return watched.size();
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }

    /** Thrown when a body stopped flowing for longer than the idle timeout. */
    public static final class StallTimeoutException extends IOException {
        StallTimeoutException(String msg) {
            super(msg);
        }
    }

    private final class Watched extends FilterInputStream {
        private final long idleNanos;
        private volatile long lastProgress = System.nanoTime();
        private volatile boolean stalled;

        Watched(InputStream in, long idleNanos) {
            super(in);
            this.idleNanos = idleNanos;
        }

        @Override
        public int read() throws IOException {
            try {
                int b = super.read();
                lastProgress = System.nanoTime();
                return b;
            } catch (IOException e) {
                throw translate(e);
            }
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            try {
                int n = super.read(buf, off, len);
                lastProgress = System.nanoTime();
                return n;
            } catch (IOException e) {
                throw translate(e);
            }
        }

        private IOException translate(IOException e) {
            if (stalled) {
                StallTimeoutException t = new StallTimeoutException(
                        "Response body stalled for more than " + idleNanos / 1_000_000 + " ms");
                t.initCause(e);
                return t;
            }
            return e;
        }

        void closeQuietly() {
            try {
                super.close();
            } catch (IOException ignored) {
                // closing is all we wanted
            }
        }

        @Override
        public void close() throws IOException {
            watched.remove(this);
            super.close();
        }
    }
}
