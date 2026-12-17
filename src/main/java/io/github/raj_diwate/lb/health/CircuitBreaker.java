package io.github.raj_diwate.lb.health;

import io.github.raj_diwate.lb.util.Ticker;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-backend circuit breaker, driven by the outcomes of real requests.
 *
 * <pre>
 *            failureThreshold consecutive failures
 *   CLOSED ─────────────────────────────────────────▶ OPEN
 *     ▲                                                 │ openDuration elapsed
 *     │ successThreshold successful trials              ▼
 *     └─────────────────────────────────────────── HALF_OPEN
 *                     any failed trial ──▶ back to OPEN (timer restarts)
 * </pre>
 *
 * <ul>
 *   <li><b>CLOSED</b>: normal. Every request is allowed; consecutive failures are counted and
 *       any success resets the count.</li>
 *   <li><b>OPEN</b>: the backend is failing. No requests are sent, so a struggling server gets
 *       room to recover and clients get a fast answer instead of waiting for timeouts.</li>
 *   <li><b>HALF_OPEN</b>: after {@code openDuration}, a few trial requests are let through to
 *       test the water. Enough successes close the circuit; one failure re-opens it.</li>
 * </ul>
 *
 * <p><b>Thread safety without locks:</b> the whole state is one immutable {@link Snapshot} held
 * in an {@link AtomicReference}. Every change reads the snapshot, computes the next one, and
 * installs it with compare-and-set; if another thread changed it meanwhile the CAS fails and we
 * retry with fresh data. State, counters and timestamps therefore always change together:
 * no thread can ever see "OPEN" with a stale failure count.
 *
 * <p><b>Usage:</b> {@link #isAvailable()} is a cheap read used to filter candidates;
 * {@link #tryAcquirePermission()} is called once a backend is chosen (it takes a half-open
 * trial slot); then exactly one of {@link #onSuccess()} / {@link #onFailure()} reports the result.
 */
public final class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    /** Notified after every state change. Used for logging and to start slow start on recovery. */
    @FunctionalInterface
    public interface Listener {
        void onStateChange(State from, State to);
    }

    /**
     * @param sinceNanos     when the current state was entered
     * @param failures       consecutive failures (CLOSED only)
     * @param trialsStarted  trial requests admitted (HALF_OPEN only)
     * @param trialSuccesses successful trials so far (HALF_OPEN only)
     */
    private record Snapshot(State state, long sinceNanos, int failures, int trialsStarted, int trialSuccesses) {
    }

    private final CircuitBreakerSettings settings;
    private final Ticker ticker;
    private final Listener listener;
    private final long openNanos;
    private final AtomicReference<Snapshot> ref;

    public CircuitBreaker(CircuitBreakerSettings settings, Ticker ticker, Listener listener) {
        this.settings = settings;
        this.ticker = ticker;
        this.listener = listener;
        this.openNanos = settings.openDuration().toNanos();
        this.ref = new AtomicReference<>(new Snapshot(State.CLOSED, ticker.nanos(), 0, 0, 0));
    }

    /** Stored state. An OPEN circuit whose timer ran out still reads OPEN until a request tries it. */
    public State state() {
        return ref.get().state();
    }

    public int consecutiveFailures() {
        return ref.get().failures();
    }

    /** Could a request be admitted right now? Read-only, so it is safe to call for every candidate. */
    public boolean isAvailable() {
        Snapshot s = ref.get();
        return switch (s.state()) {
            case CLOSED -> true;
            case OPEN -> elapsed(s) >= openNanos;
            case HALF_OPEN -> s.trialsStarted() < settings.halfOpenMaxCalls() || elapsed(s) >= openNanos;
        };
    }

    /**
     * Claims permission to send one request. In CLOSED this always succeeds; in OPEN it succeeds
     * only once the open period is over (moving to HALF_OPEN); in HALF_OPEN it succeeds while
     * trial slots remain.
     */
    public boolean tryAcquirePermission() {
        while (true) {
            Snapshot s = ref.get();
            Snapshot next;
            switch (s.state()) {
                case CLOSED -> {
                    return true;
                }
                case OPEN -> {
                    if (elapsed(s) < openNanos) {
                        return false;
                    }
                    next = new Snapshot(State.HALF_OPEN, ticker.nanos(), 0, 1, 0);
                }
                case HALF_OPEN -> {
                    if (s.trialsStarted() < settings.halfOpenMaxCalls()) {
                        next = new Snapshot(State.HALF_OPEN, s.sinceNanos(), 0, s.trialsStarted() + 1, s.trialSuccesses());
                    } else if (elapsed(s) >= openNanos) {
                        // Trials were admitted but never reported back (e.g. client hung up). Don't
                        // stay stuck in HALF_OPEN forever: start a fresh batch of trials.
                        next = new Snapshot(State.HALF_OPEN, ticker.nanos(), 0, 1, 0);
                    } else {
                        return false;
                    }
                }
                default -> throw new IllegalStateException();
            }
            if (ref.compareAndSet(s, next)) {
                notifyIfChanged(s, next);
                return true;
            }
            // Lost a race with another thread: loop and decide again on the new state.
        }
    }

    public void onSuccess() {
        while (true) {
            Snapshot s = ref.get();
            Snapshot next;
            switch (s.state()) {
                case CLOSED -> {
                    if (s.failures() == 0) {
                        return; // nothing to change: avoid a needless write on the hot path
                    }
                    next = new Snapshot(State.CLOSED, s.sinceNanos(), 0, 0, 0);
                }
                case OPEN -> {
                    return; // late answer to a request sent before the circuit opened: ignore
                }
                case HALF_OPEN -> {
                    int successes = s.trialSuccesses() + 1;
                    next = successes >= settings.successThreshold()
                            ? new Snapshot(State.CLOSED, ticker.nanos(), 0, 0, 0)
                            : new Snapshot(State.HALF_OPEN, s.sinceNanos(), 0, s.trialsStarted(), successes);
                }
                default -> throw new IllegalStateException();
            }
            if (ref.compareAndSet(s, next)) {
                notifyIfChanged(s, next);
                return;
            }
        }
    }

    public void onFailure() {
        while (true) {
            Snapshot s = ref.get();
            Snapshot next;
            switch (s.state()) {
                case CLOSED -> {
                    int failures = s.failures() + 1;
                    next = failures >= settings.failureThreshold()
                            ? new Snapshot(State.OPEN, ticker.nanos(), failures, 0, 0)
                            : new Snapshot(State.CLOSED, s.sinceNanos(), failures, 0, 0);
                }
                case OPEN -> {
                    return; // already open
                }
                case HALF_OPEN -> next = new Snapshot(State.OPEN, ticker.nanos(), 0, 0, 0);
                default -> throw new IllegalStateException();
            }
            if (ref.compareAndSet(s, next)) {
                notifyIfChanged(s, next);
                return;
            }
        }
    }

    /** Force CLOSED (admin action, or a backend re-added by config reload). */
    public void reset() {
        Snapshot s = ref.getAndSet(new Snapshot(State.CLOSED, ticker.nanos(), 0, 0, 0));
        if (s.state() != State.CLOSED) {
            listener.onStateChange(s.state(), State.CLOSED);
        }
    }

    private long elapsed(Snapshot s) {
        return ticker.nanos() - s.sinceNanos();
    }

    private void notifyIfChanged(Snapshot from, Snapshot to) {
        if (from.state() != to.state()) {
            listener.onStateChange(from.state(), to.state());
        }
    }
}
