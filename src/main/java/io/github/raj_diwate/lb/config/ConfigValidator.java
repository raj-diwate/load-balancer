package io.github.raj_diwate.lb.config;

import io.github.raj_diwate.lb.strategy.StrategyFactory;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks a parsed config and returns every problem as a readable sentence. An empty list means
 * the config is safe to apply. Rules live here, not scattered through constructors, so a bad
 * file gets one complete report.
 */
public final class ConfigValidator {

    /** Ids appear in metrics labels, cookies and URLs: keep them boring. */
    public static final Pattern ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern COOKIE_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private ConfigValidator() {
    }

    public static List<String> validate(LbConfig c) {
        List<String> p = new ArrayList<>();

        var s = c.server();
        range(p, "server.port", s.port(), 0, 65535);
        range(p, "server.adminPort", s.adminPort(), -1, 65535);
        if (s.port() != 0 && s.port().equals(s.adminPort())) {
            p.add("server.adminPort must differ from server.port");
        }
        range(p, "server.maxRequestBodyBytes", s.maxRequestBodyBytes(), 1, Integer.MAX_VALUE - 8);

        try {
            StrategyFactory.create(c.strategy());
        } catch (IllegalArgumentException e) {
            p.add("strategy: " + e.getMessage());
        }

        if (c.backends().isEmpty()) {
            p.add("backends: at least one backend is required");
        }
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < c.backends().size(); i++) {
            LbConfig.BackendConfig b = c.backends().get(i);
            String where = "backends[" + i + "]" + (b.id() != null ? " (" + b.id() + ")" : "");
            p.addAll(validateBackend(b, where));
            if (b.id() != null && !ids.add(b.id())) {
                p.add(where + ": duplicate id '" + b.id() + "'");
            }
        }

        range(p, "timeouts.connectMs", c.timeouts().connectMs(), 1, 60_000);
        range(p, "timeouts.readMs", c.timeouts().readMs(), 1, 600_000);

        var h = c.healthCheck();
        if (!h.path().startsWith("/")) {
            p.add("healthCheck.path must start with '/': " + h.path());
        }
        range(p, "healthCheck.intervalMs", h.intervalMs(), 1, 3_600_000);
        range(p, "healthCheck.timeoutMs", h.timeoutMs(), 1, 3_600_000);
        if (h.enabled() && h.timeoutMs() >= h.intervalMs()) {
            p.add("healthCheck.timeoutMs (" + h.timeoutMs() + ") must be less than intervalMs (" + h.intervalMs() + ")");
        }
        range(p, "healthCheck.unhealthyThreshold", h.unhealthyThreshold(), 1, 100);
        range(p, "healthCheck.healthyThreshold", h.healthyThreshold(), 1, 100);

        var cb = c.circuitBreaker();
        range(p, "circuitBreaker.failureThreshold", cb.failureThreshold(), 1, 1000);
        range(p, "circuitBreaker.openDurationMs", cb.openDurationMs(), 1, 3_600_000);
        range(p, "circuitBreaker.halfOpenMaxCalls", cb.halfOpenMaxCalls(), 1, 1000);
        range(p, "circuitBreaker.successThreshold", cb.successThreshold(), 1, 1000);
        if (cb.successThreshold() > cb.halfOpenMaxCalls()) {
            p.add("circuitBreaker.successThreshold must be <= halfOpenMaxCalls, or a half-open circuit can never close");
        }

        range(p, "slowStart.durationMs", c.slowStart().durationMs(), 0, 3_600_000);
        range(p, "retry.maxRetries", c.retry().maxRetries(), 0, 10);
        for (Integer st : c.retry().retryOnStatuses()) {
            if (st == null || st < 500 || st > 599) {
                p.add("retry.retryOnStatuses may only contain 5xx codes, got " + st);
            }
        }
        range(p, "drain.timeoutMs", c.drain().timeoutMs(), 0, 3_600_000);

        var st = c.sticky();
        if (!st.mode().equalsIgnoreCase("none") && !st.mode().equalsIgnoreCase("cookie")) {
            p.add("sticky.mode must be 'none' or 'cookie' (for IP stickiness use strategy: consistent-hash), got '"
                    + st.mode() + "'");
        }
        if (!COOKIE_NAME.matcher(st.cookieName()).matches()) {
            p.add("sticky.cookieName must be letters, digits, '_' or '-'");
        }
        range(p, "sticky.maxAgeSeconds", st.maxAgeSeconds(), 0, 365L * 24 * 3600);
        return p;
    }

    /** Rules for one backend entry; also used by the admin API's "add backend". */
    public static List<String> validateBackend(LbConfig.BackendConfig b, String where) {
        List<String> p = new ArrayList<>();
        if (b.id() == null || !ID.matcher(b.id()).matches()) {
            p.add(where + ": id is required and may only contain letters, digits, '_', '.', '-' (max 64)");
        }
        if (b.url() == null) {
            p.add(where + ": url is required");
        } else {
            try {
                URI u = URI.create(b.url());
                if (!"http".equals(u.getScheme()) && !"https".equals(u.getScheme())) {
                    p.add(where + ": url must start with http:// or https://, got " + b.url());
                } else if (u.getHost() == null) {
                    p.add(where + ": url has no host: " + b.url());
                } else if (u.getRawQuery() != null || u.getRawFragment() != null) {
                    p.add(where + ": url must not have a query or fragment: " + b.url());
                }
            } catch (IllegalArgumentException e) {
                p.add(where + ": url is not valid: " + b.url());
            }
        }
        range(p, where + ".weight", b.weight(), 1, 1000);
        return p;
    }

    private static void range(List<String> p, String name, Number v, long min, long max) {
        if (v == null || v.longValue() < min || v.longValue() > max) {
            p.add(name + " must be between " + min + " and " + max + ", got " + v);
        }
    }
}
