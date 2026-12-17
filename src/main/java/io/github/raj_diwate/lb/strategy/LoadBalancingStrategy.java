package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;

import java.util.List;
import java.util.Optional;

/**
 * Chooses one backend for a request.
 *
 * <p>Contract:
 * <ul>
 *   <li>{@code candidates} contains only backends that may take traffic right now (healthy,
 *       not draining, circuit closed). Health logic lives in the pool, not in strategies.</li>
 *   <li>The list may differ between calls (a backend failed or was added), so strategies must
 *       not assume a fixed size or order.</li>
 *   <li>Implementations are called concurrently from many request threads and must be
 *       thread-safe.</li>
 *   <li>Returns empty only if {@code candidates} is empty.</li>
 * </ul>
 */
public interface LoadBalancingStrategy {

    Optional<Backend> select(List<Backend> candidates, RequestContext ctx);

    /** Name used in config and metrics, e.g. "round-robin". */
    String name();

    /**
     * Whether the selector may turn down this strategy's pick to ramp up a recovering backend.
     * True for load-spreading strategies; false for hash-based ones, where the whole point is
     * that a key always lands on the same backend.
     */
    default boolean supportsSlowStart() {
        return true;
    }

    /**
     * True if calling {@link #select} changes the strategy's state (round robin's counter,
     * weighted round robin's scores). The selector then never asks it twice for one request:
     * a second call would use up another backend's turn and skew the distribution.
     * Stateless strategies (least connections, P2C, hashing) can safely be asked again.
     */
    default boolean selectionHasSideEffects() {
        return false;
    }
}
