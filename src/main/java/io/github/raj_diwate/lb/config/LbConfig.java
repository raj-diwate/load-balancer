package io.github.raj_diwate.lb.config;

import java.util.List;
import java.util.Set;

/**
 * The shape of config.yaml. Every section and field is optional: compact constructors fill in
 * defaults, so a minimal file only needs {@code backends}.
 *
 * <p>Constructors never throw. Validation is a separate step ({@link ConfigValidator}) so a
 * broken file reports <i>all</i> its problems at once instead of one per attempt.
 */
public record LbConfig(
        ServerConfig server,
        String strategy,
        List<BackendConfig> backends,
        TimeoutsConfig timeouts,
        HealthCheckConfig healthCheck,
        CircuitBreakerConfig circuitBreaker,
        SlowStartConfig slowStart,
        RetryConfig retry,
        DrainConfig drain,
        StickyConfig sticky) {

    public LbConfig {
        server = server != null ? server : new ServerConfig(null, null, null, null);
        strategy = strategy != null ? strategy : "round-robin";
        backends = backends != null ? List.copyOf(backends) : List.of();
        timeouts = timeouts != null ? timeouts : new TimeoutsConfig(null, null);
        healthCheck = healthCheck != null ? healthCheck : new HealthCheckConfig(null, null, null, null, null, null);
        circuitBreaker = circuitBreaker != null ? circuitBreaker : new CircuitBreakerConfig(null, null, null, null, null);
        slowStart = slowStart != null ? slowStart : new SlowStartConfig(null);
        retry = retry != null ? retry : new RetryConfig(null, null, null);
        drain = drain != null ? drain : new DrainConfig(null);
        sticky = sticky != null ? sticky : new StickyConfig(null, null, null, null);
    }

    /** @param adminToken if set, mutating admin endpoints require {@code Authorization: Bearer <token>} */
    public record ServerConfig(Integer port, Integer adminPort, String adminToken, Long maxRequestBodyBytes) {
        public ServerConfig {
            port = port != null ? port : 8080;
            adminPort = adminPort != null ? adminPort : 9090;
            adminToken = adminToken == null || adminToken.isBlank() ? null : adminToken;
            maxRequestBodyBytes = maxRequestBodyBytes != null ? maxRequestBodyBytes : 10L * 1024 * 1024;
        }
    }

    public record BackendConfig(String id, String url, Integer weight) {
        public BackendConfig {
            weight = weight != null ? weight : 1;
        }
    }

    public record TimeoutsConfig(Long connectMs, Long readMs) {
        public TimeoutsConfig {
            connectMs = connectMs != null ? connectMs : 1_000L;
            readMs = readMs != null ? readMs : 5_000L;
        }
    }

    public record HealthCheckConfig(Boolean enabled, String path, Long intervalMs, Long timeoutMs,
                                    Integer unhealthyThreshold, Integer healthyThreshold) {
        public HealthCheckConfig {
            enabled = enabled != null ? enabled : true;
            path = path != null ? path : "/health";
            intervalMs = intervalMs != null ? intervalMs : 2_000L;
            timeoutMs = timeoutMs != null ? timeoutMs : 1_000L;
            unhealthyThreshold = unhealthyThreshold != null ? unhealthyThreshold : 3;
            healthyThreshold = healthyThreshold != null ? healthyThreshold : 2;
        }
    }

    /** @param countServerErrors whether 5xx responses count as passive failures */
    public record CircuitBreakerConfig(Integer failureThreshold, Long openDurationMs, Integer halfOpenMaxCalls,
                                       Integer successThreshold, Boolean countServerErrors) {
        public CircuitBreakerConfig {
            failureThreshold = failureThreshold != null ? failureThreshold : 5;
            openDurationMs = openDurationMs != null ? openDurationMs : 10_000L;
            halfOpenMaxCalls = halfOpenMaxCalls != null ? halfOpenMaxCalls : 3;
            successThreshold = successThreshold != null ? successThreshold : 2;
            countServerErrors = countServerErrors != null ? countServerErrors : true;
        }
    }

    public record SlowStartConfig(Long durationMs) {
        public SlowStartConfig {
            durationMs = durationMs != null ? durationMs : 30_000L;
        }
    }

    public record RetryConfig(Integer maxRetries, Boolean retryNonIdempotentOnConnectFailure, Set<Integer> retryOnStatuses) {
        public RetryConfig {
            maxRetries = maxRetries != null ? maxRetries : 2;
            retryNonIdempotentOnConnectFailure = retryNonIdempotentOnConnectFailure != null
                    ? retryNonIdempotentOnConnectFailure : true;
            retryOnStatuses = retryOnStatuses != null ? Set.copyOf(retryOnStatuses) : Set.of(502, 503, 504);
        }
    }

    public record DrainConfig(Long timeoutMs) {
        public DrainConfig {
            timeoutMs = timeoutMs != null ? timeoutMs : 30_000L;
        }
    }

    /**
     * @param mode          "none" or "cookie" (IP stickiness = {@code strategy: consistent-hash})
     * @param secret        HMAC key for cookie values; set it when running several LB instances
     *                      so they all accept each other's cookies. Random per process if empty.
     * @param maxAgeSeconds cookie lifetime; 0 = session cookie (until the browser closes)
     */
    public record StickyConfig(String mode, String cookieName, String secret, Long maxAgeSeconds) {
        public StickyConfig {
            mode = mode != null ? mode : "none";
            cookieName = cookieName != null ? cookieName : "LB_STICKY";
            secret = secret == null || secret.isBlank() ? null : secret;
            maxAgeSeconds = maxAgeSeconds != null ? maxAgeSeconds : 0L;
        }
    }
}
