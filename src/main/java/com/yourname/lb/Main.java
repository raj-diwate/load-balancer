package com.yourname.lb;

import com.yourname.lb.backend.BackendSpec;
import com.yourname.lb.health.HealthCheckSettings;
import com.yourname.lb.proxy.ProxySettings;
import com.yourname.lb.proxy.RetryPolicy;
import com.yourname.lb.strategy.LoadBalancingStrategy;
import com.yourname.lb.strategy.StrategyFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Entry point.
 *
 * <pre>
 * java -jar target/load-balancer.jar --port 8080 --strategy least-connections \
 *      --backends http://localhost:9001,http://localhost:9002@3,http://localhost:9003
 * </pre>
 *
 * Stage 6 replaces these flags with config.yaml.
 */
public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        if (opts.containsKey("help") || !opts.containsKey("backends")) {
            System.out.println("""
                    Usage: java -jar load-balancer.jar --backends <list> [options]
                      --port <n>                listen port (default 8080)
                      --backends <list>         comma-separated URLs, optional @weight:
                                                http://localhost:9001,http://localhost:9002@3
                      --strategy <name>         round-robin (default), weighted-round-robin,
                                                least-connections, consistent-hash, p2c
                      --health-interval-ms <n>  active check interval, default 2000 (0 = off)
                      --slow-start-ms <n>       ramp-up after recovery, default 30000
                      --max-retries <n>         retries on other backends, default 2
                      --admin-port <n>          /metrics and /admin/status, default 9090 (-1 = off)
                      --connect-timeout-ms <n>  default 1000
                      --read-timeout-ms <n>     default 5000
                      --max-body-bytes <n>      default 10485760
                    """);
            System.exit(opts.containsKey("help") ? 0 : 2);
        }

        ProxySettings proxy = new ProxySettings(
                Integer.parseInt(opts.getOrDefault("port", "8080")),
                Duration.ofMillis(Long.parseLong(opts.getOrDefault("connect-timeout-ms", "1000"))),
                Duration.ofMillis(Long.parseLong(opts.getOrDefault("read-timeout-ms", "5000"))),
                Long.parseLong(opts.getOrDefault("max-body-bytes", String.valueOf(10L * 1024 * 1024))),
                "http");
        long healthMs = Long.parseLong(opts.getOrDefault("health-interval-ms", "2000"));
        HealthCheckSettings health = healthMs == 0
                ? HealthCheckSettings.disabled()
                : new HealthCheckSettings(true, "/health", Duration.ofMillis(healthMs),
                        Duration.ofMillis(Math.max(1, healthMs / 2)), 3, 2);
        LbOptions options = LbOptions.defaults(proxy.port())
                .withProxy(proxy)
                .withHealthCheck(health)
                .withSlowStart(Duration.ofMillis(Long.parseLong(opts.getOrDefault("slow-start-ms", "30000"))))
                .withAdminPort(Integer.parseInt(opts.getOrDefault("admin-port", "9090")))
                .withRetry(new RetryPolicy(Integer.parseInt(opts.getOrDefault("max-retries", "2")), true,
                        RetryPolicy.defaults().retryOnStatuses()));

        List<BackendSpec> backends = parseBackends(opts.get("backends"));
        LoadBalancingStrategy strategy = StrategyFactory.create(opts.getOrDefault("strategy", "round-robin"));

        LoadBalancer lb = new LoadBalancer(options, backends, strategy).start();
        log.info("Strategy {} over {}", strategy.name(),
                backends.stream().map(b -> b.id() + "=" + b.url() + "@" + b.weight()).toList());

        // Graceful shutdown on Ctrl+C / docker stop (SIGTERM): finish in-flight requests first.
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("shutdown").unstarted(() -> lb.stop(5)));
    }

    /** "http://a:1,http://b:2@3" -> b1(weight 1), b2(weight 3). Ids are b1..bn in order. */
    static List<BackendSpec> parseBackends(String spec) {
        List<BackendSpec> out = new ArrayList<>();
        String[] parts = spec.split(",");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            int at = part.lastIndexOf('@');
            int weight = at > 0 ? Integer.parseInt(part.substring(at + 1)) : 1;
            String url = at > 0 ? part.substring(0, at) : part;
            out.add(new BackendSpec("b" + (i + 1), URI.create(url), weight));
        }
        return out;
    }

    /** Minimal "--key value" parser; "--flag" alone maps to "true". */
    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("Unexpected argument: " + args[i]);
            }
            String key = args[i].substring(2);
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                out.put(key, args[++i]);
            } else {
                out.put(key, "true");
            }
        }
        return out;
    }
}
