package com.yourname.lb;

import com.yourname.lb.config.ConfigException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Entry point.
 *
 * <pre>
 * java -jar target/load-balancer.jar                      # uses ./config.yaml
 * java -jar target/load-balancer.jar --config /etc/lb/config.yaml
 * </pre>
 * The config path can also come from the {@code LB_CONFIG} environment variable (handy in Docker).
 */
public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Path config = Path.of(configPath(args));
        if (!Files.isReadable(config)) {
            System.err.println("Config file not found: " + config.toAbsolutePath()
                    + "\nUsage: java -jar load-balancer.jar [--config <path>]   (or set LB_CONFIG)");
            System.exit(2);
        }

        LoadBalancer lb;
        try {
            lb = LoadBalancer.fromConfigFile(config);
        } catch (ConfigException e) {
            // Fail fast at startup: never come up half-configured.
            System.err.println(e.getMessage());
            System.exit(2);
            return;
        }
        lb.start();
        log.info("Load balancer up: proxy :{}, admin :{}, strategy {}, {} backends, config {}",
                lb.port(), lb.adminPort(), lb.selector().strategy().name(), lb.pool().size(), config.toAbsolutePath());

        // Graceful shutdown on Ctrl+C / docker stop (SIGTERM): finish in-flight requests first.
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("shutdown").unstarted(() -> lb.stop(5)));
    }

    static String configPath(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--config".equals(args[i]) && i + 1 < args.length) {
                return args[i + 1];
            }
            if ("--help".equals(args[i]) || "-h".equals(args[i])) {
                System.out.println("Usage: java -jar load-balancer.jar [--config <path>]   (default ./config.yaml, or LB_CONFIG)");
                System.exit(0);
            }
        }
        String env = System.getenv("LB_CONFIG");
        return env != null && !env.isBlank() ? env : "config.yaml";
    }
}
