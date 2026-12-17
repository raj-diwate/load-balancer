package com.yourname.lb;

import com.yourname.lb.backend.Backend;
import com.yourname.lb.proxy.ProxySettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Entry point.
 *
 * <pre>
 * java -jar target/load-balancer.jar --port 8080 --backend http://localhost:9001 \
 *      --connect-timeout-ms 1000 --read-timeout-ms 5000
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
        if (opts.containsKey("help") || !opts.containsKey("backend")) {
            System.out.println("""
                    Usage: java -jar load-balancer.jar --backend <url> [options]
                      --port <n>                listen port (default 8080)
                      --backend <url>           backend base URL, e.g. http://localhost:9001
                      --connect-timeout-ms <n>  default 1000
                      --read-timeout-ms <n>     default 5000
                      --max-body-bytes <n>      default 10485760
                    """);
            System.exit(opts.containsKey("help") ? 0 : 2);
        }

        ProxySettings settings = new ProxySettings(
                Integer.parseInt(opts.getOrDefault("port", "8080")),
                Duration.ofMillis(Long.parseLong(opts.getOrDefault("connect-timeout-ms", "1000"))),
                Duration.ofMillis(Long.parseLong(opts.getOrDefault("read-timeout-ms", "5000"))),
                Long.parseLong(opts.getOrDefault("max-body-bytes", String.valueOf(10L * 1024 * 1024))),
                "http");
        Backend backend = new Backend("b1", URI.create(opts.get("backend")));

        LoadBalancer lb = new LoadBalancer(settings, backend).start();
        log.info("Forwarding to {}", backend);

        // Graceful shutdown on Ctrl+C / docker stop (SIGTERM): finish in-flight requests first.
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("shutdown").unstarted(() -> lb.stop(5)));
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
