package io.github.raj_diwate.lb.proxy;

import java.time.Duration;

/**
 * Proxy-level settings. In stage 6 these are loaded from config.yaml.
 *
 * @param port                listen port for client traffic (0 = pick a free port, for tests)
 * @param connectTimeout      max time to open a TCP connection to a backend
 * @param readTimeout         max time to wait for a backend's response headers
 * @param maxRequestBodyBytes larger request bodies are rejected with 413
 * @param scheme              scheme clients use to reach us, sent as X-Forwarded-Proto
 */
public record ProxySettings(
        int port,
        Duration connectTimeout,
        Duration readTimeout,
        long maxRequestBodyBytes,
        String scheme) {

    public ProxySettings {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        if (connectTimeout.isNegative() || connectTimeout.isZero()
                || readTimeout.isNegative() || readTimeout.isZero()) {
            throw new IllegalArgumentException("timeouts must be positive");
        }
        if (maxRequestBodyBytes <= 0 || maxRequestBodyBytes > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("maxRequestBodyBytes out of range");
        }
    }

    public static ProxySettings defaults(int port) {
        return new ProxySettings(port, Duration.ofSeconds(1), Duration.ofSeconds(5), 10L * 1024 * 1024, "http");
    }

    public ProxySettings withReadTimeout(Duration d) {
        return new ProxySettings(port, connectTimeout, d, maxRequestBodyBytes, scheme);
    }

    public ProxySettings withMaxRequestBodyBytes(long max) {
        return new ProxySettings(port, connectTimeout, readTimeout, max, scheme);
    }
}
