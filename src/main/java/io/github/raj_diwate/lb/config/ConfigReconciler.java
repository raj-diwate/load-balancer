package io.github.raj_diwate.lb.config;

import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.proxy.RetryPolicy;
import io.github.raj_diwate.lb.strategy.LoadBalancingStrategy;
import io.github.raj_diwate.lb.strategy.StrategyFactory;
import io.github.raj_diwate.lb.sticky.StickySettings;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Applies a new config to a running load balancer by diffing it against the current state,
 * the same idea as Kubernetes reconciliation: "make reality match the file".
 *
 * <p>Backend rules (matched by id):
 * <ul>
 *   <li><b>new id</b>: added, starting in slow start.</li>
 *   <li><b>missing id</b>: drained, then removed, never dropped mid-request.</li>
 *   <li><b>same id, new weight</b>: weight updated in place; health, circuit state, counters
 *       and in-flight requests are kept.</li>
 *   <li><b>same id, new URL</b>: it's a different server. The new one replaces the old in the
 *       pool atomically; the old one gets no new traffic and its in-flight requests finish.</li>
 *   <li><b>id that was being removed reappears</b>: removal is cancelled.</li>
 * </ul>
 *
 * <p>Also hot: strategy, retry policy, sticky settings, drain timeout, admin token. Everything
 * else (ports, timeouts, health check and circuit breaker tuning, slow start) is reported as
 * "restart required" instead of being half-applied.
 */
public final class ConfigReconciler {

    private ConfigReconciler() {
    }

    public static ReloadResult apply(LoadBalancer lb, LbConfig current, LbConfig next) {
        List<String> applied = new ArrayList<>();
        List<String> restart = new ArrayList<>();

        reconcileBackends(lb, next, applied);

        LoadBalancingStrategy nextStrategy = StrategyFactory.create(next.strategy());
        if (!nextStrategy.name().equals(lb.selector().strategy().name())) {
            applied.add("strategy " + lb.selector().strategy().name() + " -> " + nextStrategy.name());
            lb.selector().setStrategy(nextStrategy);
        }

        RetryPolicy nextRetry = ConfigMapper.retry(next);
        if (!nextRetry.equals(lb.retryExecutor().policy())) {
            applied.add("retry policy -> " + nextRetry);
            lb.retryExecutor().setPolicy(nextRetry);
        }

        StickySettings oldSticky = lb.sticky().settings();
        StickySettings nextSticky = ConfigMapper.sticky(next, oldSticky);
        if (oldSticky.mode() != nextSticky.mode() || !oldSticky.cookieName().equals(nextSticky.cookieName())
                || !oldSticky.maxAge().equals(nextSticky.maxAge()) || !Arrays.equals(oldSticky.secret(), nextSticky.secret())) {
            applied.add("sticky sessions -> " + nextSticky.mode() + " (cookie " + nextSticky.cookieName() + ")");
            lb.sticky().update(nextSticky);
        }

        Duration drain = Duration.ofMillis(next.drain().timeoutMs());
        if (!drain.equals(lb.drainTimeout())) {
            applied.add("drain timeout -> " + drain.toMillis() + " ms");
            lb.setDrainTimeout(drain);
        }

        if (!java.util.Objects.equals(current.server().adminToken(), next.server().adminToken())) {
            applied.add("admin token changed");
            lb.setAdminToken(next.server().adminToken());
        }

        if (!current.server().port().equals(next.server().port())
                || !current.server().adminPort().equals(next.server().adminPort())) {
            restart.add("server ports");
        }
        if (!current.server().maxRequestBodyBytes().equals(next.server().maxRequestBodyBytes())) {
            restart.add("server.maxRequestBodyBytes");
        }
        if (!current.timeouts().equals(next.timeouts())) {
            restart.add("timeouts");
        }
        if (!current.healthCheck().equals(next.healthCheck())) {
            restart.add("healthCheck");
        }
        if (!current.circuitBreaker().equals(next.circuitBreaker())) {
            restart.add("circuitBreaker");
        }
        if (!current.slowStart().equals(next.slowStart())) {
            restart.add("slowStart");
        }
        return new ReloadResult(applied, restart);
    }

    private static void reconcileBackends(LoadBalancer lb, LbConfig next, List<String> applied) {
        Map<String, BackendSpec> wanted = new LinkedHashMap<>();
        for (BackendSpec spec : ConfigMapper.backends(next)) {
            wanted.put(spec.id(), spec);
        }

        for (Backend b : lb.pool().all()) {
            BackendSpec spec = wanted.remove(b.id());
            if (spec == null) {
                if (!lb.isPendingRemoval(b)) {
                    applied.add("removing " + b.id() + " (draining " + b.activeRequests() + " in-flight)");
                    lb.drainAndRemove(b.id(), lb.drainTimeout());
                }
                continue;
            }
            if (lb.cancelRemoval(b)) {
                applied.add("kept " + b.id() + " (cancelled pending removal)");
            }
            if (!sameUrl(b, spec)) {
                Backend replacement = lb.newBackend(spec);
                replacement.markRecovered(); // a new server: ramp it up
                lb.pool().replace(b, replacement);
                applied.add(b.id() + " url " + b.baseUri() + " -> " + replacement.baseUri());
            } else if (b.weight() != spec.weight()) {
                applied.add(b.id() + " weight " + b.weight() + " -> " + spec.weight());
                b.setWeight(spec.weight());
            }
        }

        for (BackendSpec spec : wanted.values()) { // ids not in the pool yet
            lb.addBackend(spec);
            applied.add("added " + spec.id() + " " + spec.url() + " weight " + spec.weight());
        }
    }

    private static boolean sameUrl(Backend b, BackendSpec spec) {
        String s = spec.url().toString();
        String normalized = s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
        return b.baseUri().toString().equals(normalized);
    }
}
