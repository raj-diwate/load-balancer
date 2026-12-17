package io.github.raj_diwate.lb.config;

import io.github.raj_diwate.lb.LbOptions;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.health.CircuitBreakerSettings;
import io.github.raj_diwate.lb.health.HealthCheckSettings;
import io.github.raj_diwate.lb.proxy.ProxySettings;
import io.github.raj_diwate.lb.proxy.RetryPolicy;
import io.github.raj_diwate.lb.sticky.StickySettings;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/** Turns the file format ({@link LbConfig}) into the runtime types the load balancer uses. */
public final class ConfigMapper {

    private ConfigMapper() {
    }

    public static LbOptions toOptions(LbConfig c, StickySettings previousSticky) {
        var s = c.server();
        var h = c.healthCheck();
        var cb = c.circuitBreaker();
        return new LbOptions(
                new ProxySettings(s.port(), Duration.ofMillis(c.timeouts().connectMs()),
                        Duration.ofMillis(c.timeouts().readMs()), s.maxRequestBodyBytes(), "http"),
                new HealthCheckSettings(h.enabled(), h.path(), Duration.ofMillis(h.intervalMs()),
                        Duration.ofMillis(h.timeoutMs()), h.unhealthyThreshold(), h.healthyThreshold()),
                new CircuitBreakerSettings(cb.failureThreshold(), Duration.ofMillis(cb.openDurationMs()),
                        cb.halfOpenMaxCalls(), cb.successThreshold()),
                retry(c),
                Duration.ofMillis(c.slowStart().durationMs()),
                cb.countServerErrors(),
                Duration.ofMillis(c.drain().timeoutMs()),
                s.adminPort(),
                s.adminToken(),
                sticky(c, previousSticky));
    }

    public static RetryPolicy retry(LbConfig c) {
        return new RetryPolicy(c.retry().maxRetries(), c.retry().retryNonIdempotentOnConnectFailure(),
                c.retry().retryOnStatuses());
    }

    /**
     * Without a configured secret a random one is generated, and it must survive reloads:
     * a new random key on every reload would silently invalidate every client's cookie.
     */
    public static StickySettings sticky(LbConfig c, StickySettings previous) {
        var st = c.sticky();
        StickySettings.Mode mode = StickySettings.parseMode(st.mode());
        byte[] secret = st.secret() != null
                ? st.secret().getBytes(java.nio.charset.StandardCharsets.UTF_8)
                : (previous != null ? previous.secret() : StickySettings.none().secret());
        return new StickySettings(mode, st.cookieName(), secret, Duration.ofSeconds(st.maxAgeSeconds()));
    }

    public static List<BackendSpec> backends(LbConfig c) {
        return c.backends().stream().map(ConfigMapper::backend).toList();
    }

    public static BackendSpec backend(LbConfig.BackendConfig b) {
        return new BackendSpec(b.id(), URI.create(b.url()), b.weight());
    }
}
