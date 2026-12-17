package io.github.raj_diwate.lb.strategy;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StrategyFactoryTest {

    @Test
    void createsEveryNamedStrategy() {
        for (String name : StrategyFactory.NAMES) {
            assertThat(StrategyFactory.create(name).name()).isEqualTo(name);
        }
    }

    @Test
    void acceptsAliasesAndCase() {
        assertThat(StrategyFactory.create("IP-Hash")).isInstanceOf(ConsistentHashStrategy.class);
        assertThat(StrategyFactory.create(" rr ")).isInstanceOf(RoundRobinStrategy.class);
    }

    @Test
    void rejectsUnknownNamesWithHelpfulMessage() {
        assertThatThrownBy(() -> StrategyFactory.create("random"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("least-connections");
    }
}
