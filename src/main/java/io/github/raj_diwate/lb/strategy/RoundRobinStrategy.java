package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Each backend in turn: A, B, C, A, B, C...
 *
 * <p>Thread safety comes from a single {@link AtomicInteger}: {@code getAndIncrement()} is one
 * atomic CPU instruction (lock-free), so two threads can never get the same ticket.
 * {@code floorMod} keeps the index valid even after the counter overflows past
 * Integer.MAX_VALUE and goes negative (plain {@code %} would give a negative index there).
 *
 * <p>Ignores weights and load: best when backends are identical and requests cost about the same.
 */
public final class RoundRobinStrategy implements LoadBalancingStrategy {

    private final AtomicInteger counter;

    public RoundRobinStrategy() {
        this(0);
    }

    /** Starting value, so tests can check overflow behaviour. */
    RoundRobinStrategy(int start) {
        this.counter = new AtomicInteger(start);
    }

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        int index = Math.floorMod(counter.getAndIncrement(), candidates.size());
        return Optional.of(candidates.get(index));
    }

    @Override
    public String name() {
        return "round-robin";
    }

    @Override
    public boolean selectionHasSideEffects() {
        return true;
    }
}
