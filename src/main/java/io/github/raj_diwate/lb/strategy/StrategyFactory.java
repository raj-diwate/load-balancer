package io.github.raj_diwate.lb.strategy;

import java.util.List;
import java.util.Locale;

/** Creates a strategy from its config name. */
public final class StrategyFactory {

    public static final List<String> NAMES = List.of(
            "round-robin", "weighted-round-robin", "least-connections", "consistent-hash", "p2c");

    private StrategyFactory() {
    }

    public static LoadBalancingStrategy create(String name) {
        return switch (name.trim().toLowerCase(Locale.ROOT)) {
            case "round-robin", "rr" -> new RoundRobinStrategy();
            case "weighted-round-robin", "wrr" -> new WeightedRoundRobinStrategy();
            case "least-connections", "least-conn" -> new LeastConnectionsStrategy();
            case "consistent-hash", "ip-hash" -> new ConsistentHashStrategy();
            case "p2c", "power-of-two", "power-of-two-choices" -> new PowerOfTwoChoicesStrategy();
            default -> throw new IllegalArgumentException(
                    "Unknown strategy '" + name + "'. Valid: " + String.join(", ", NAMES));
        };
    }
}
