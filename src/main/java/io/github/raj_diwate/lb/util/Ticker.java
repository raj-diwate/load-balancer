package io.github.raj_diwate.lb.util;

/**
 * Source of monotonic time in nanoseconds.
 *
 * <p>Code that reasons about time (circuit breaker timeouts, slow start ramps, rate limits) asks
 * a Ticker instead of calling {@code System.nanoTime()} directly. Production uses
 * {@link #SYSTEM}; tests pass a fake ticker they can move forward by hand, so a test of a
 * "10-second open circuit" runs in microseconds and never flakes.
 *
 * <p>nanoTime, not currentTimeMillis: wall-clock time can jump (NTP, daylight saving),
 * monotonic time can't.
 */
@FunctionalInterface
public interface Ticker {

    long nanos();

    Ticker SYSTEM = System::nanoTime;
}
