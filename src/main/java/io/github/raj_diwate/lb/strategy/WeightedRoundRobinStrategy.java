package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Smooth weighted round robin (the algorithm nginx uses).
 *
 * <p>Naive weighted round robin with weights A=5, B=1, C=1 sends A,A,A,A,A,B,C: five requests
 * in a row hit A. The smooth version spreads them out: A,A,B,A,C,A,A. Same proportions, but no
 * bursts.
 *
 * <p>How it works, on every pick:
 * <ol>
 *   <li>each backend's {@code current} score grows by its weight;</li>
 *   <li>the backend with the highest {@code current} wins;</li>
 *   <li>the winner's {@code current} drops by the total weight.</li>
 * </ol>
 * Over any window of {@code totalWeight} picks, each backend is chosen exactly {@code weight}
 * times.
 *
 * <p>Thread safety: the scores form shared state that must change together, so one small lock
 * guards them. The critical section is a loop over a handful of backends: nanoseconds.
 */
public final class WeightedRoundRobinStrategy implements LoadBalancingStrategy {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Integer> current = new HashMap<>();
    /** Ids and weights of the last candidate list; when it changes, start from a clean slate. */
    private String lastSignature = "";

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        if (candidates.size() == 1) {
            return Optional.of(candidates.get(0));
        }
        lock.lock();
        try {
            String signature = signature(candidates);
            if (!signature.equals(lastSignature)) {
                // A backend joined, left or changed weight. Old scores would bias the next picks.
                current.clear();
                lastSignature = signature;
            }
            int total = 0;
            Backend best = null;
            int bestScore = Integer.MIN_VALUE;
            for (Backend b : candidates) {
                int w = b.effectiveWeight();
                total += w;
                int score = current.merge(b.id(), w, Integer::sum);
                if (score > bestScore) {
                    bestScore = score;
                    best = b;
                }
            }
            current.merge(best.id(), -total, Integer::sum);
            return Optional.of(best);
        } finally {
            lock.unlock();
        }
    }

    private static String signature(List<Backend> candidates) {
        StringBuilder sb = new StringBuilder();
        for (Backend b : candidates) {
            sb.append(b.id()).append(':').append(b.effectiveWeight()).append(',');
        }
        return sb.toString();
    }

    @Override
    public String name() {
        return "weighted-round-robin";
    }

    @Override
    public boolean selectionHasSideEffects() {
        return true;
    }
}
