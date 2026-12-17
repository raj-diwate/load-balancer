package io.github.raj_diwate.lb;

import io.github.raj_diwate.lb.config.ConfigException;
import io.github.raj_diwate.lb.util.NetworkDefaults;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Entry point.
 *
 * <pre>
 * java -jar target/load-balancer.jar                      # uses ./config.yaml
 * java -jar target/load-balancer.jar --config /etc/lb/config.yaml
 * </pre>
 * The config path can also come from the {@code LB_CONFIG} environment variable (handy in Docker).
 *
 * <p>{@link #main} only translates outcomes into exit codes; the logic is in {@link #start},
 * which returns or throws instead of calling {@code System.exit}, so it can be tested.
 */
public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    static final String USAGE = "Usage: java -jar load-balancer.jar [--config <path>]   (default ./config.yaml, or env LB_CONFIG)";

    private Main() {
    }

    /** Startup refused: message for the user, and the process exit code. */
    static final class StartupException extends Exception {
        final int exitCode;

        StartupException(String message, int exitCode) {
            super(message);
            this.exitCode = exitCode;
        }
    }

    public static void main(String[] args) {
        NetworkDefaults.apply(); // before anything creates an HttpServer
        try {
            LoadBalancer lb = start(args, System.getenv());
            // Graceful shutdown on Ctrl+C / docker stop (SIGTERM): finish in-flight requests first.
            Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("shutdown").unstarted(() -> lb.stop(5)));
        } catch (StartupException e) {
            (e.exitCode == 0 ? System.out : System.err).println(e.getMessage());
            System.exit(e.exitCode);
        }
    }

    /** Parses arguments, loads and validates the config, starts everything. */
    static LoadBalancer start(String[] args, Map<String, String> env) throws StartupException {
        Path config = Path.of(configPath(args, env));
        if (!Files.isReadable(config)) {
            throw new StartupException("Config file not found: " + config.toAbsolutePath() + "\n" + USAGE, 2);
        }
        try {
            LoadBalancer lb = LoadBalancer.fromConfigFile(config).start();
            log.info("Load balancer up: proxy :{}, admin :{}, strategy {}, {} backends, config {}",
                    lb.port(), lb.adminPort(), lb.selector().strategy().name(), lb.pool().size(),
                    config.toAbsolutePath());
            return lb;
        } catch (ConfigException e) {
            // Fail fast at startup: never come up half-configured.
            throw new StartupException(e.getMessage(), 2);
        } catch (IOException e) {
            // Typically "Address already in use".
            throw new StartupException("Cannot start: " + e.getMessage(), 1);
        }
    }

    static String configPath(String[] args, Map<String, String> env) throws StartupException {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config" -> {
                    if (i + 1 >= args.length) {
                        throw new StartupException("--config needs a path\n" + USAGE, 2);
                    }
                    return args[i + 1];
                }
                case "--help", "-h" -> throw new StartupException(USAGE, 0);
                default -> throw new StartupException("Unknown argument: " + args[i] + "\n" + USAGE, 2);
            }
        }
        String fromEnv = env.get("LB_CONFIG");
        return fromEnv != null && !fromEnv.isBlank() ? fromEnv : "config.yaml";
    }
}
