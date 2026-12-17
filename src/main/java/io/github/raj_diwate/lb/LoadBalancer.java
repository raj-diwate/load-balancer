package io.github.raj_diwate.lb;

import io.github.raj_diwate.lb.admin.AdminServer;
import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.BackendPool;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.backend.SlowStart;
import io.github.raj_diwate.lb.config.ConfigException;
import io.github.raj_diwate.lb.config.ConfigLoader;
import io.github.raj_diwate.lb.config.ConfigMapper;
import io.github.raj_diwate.lb.config.ConfigReconciler;
import io.github.raj_diwate.lb.config.ConfigWatcher;
import io.github.raj_diwate.lb.config.LbConfig;
import io.github.raj_diwate.lb.config.ReloadResult;
import io.github.raj_diwate.lb.health.ActiveHealthChecker;
import io.github.raj_diwate.lb.health.PassiveHealthTracker;
import io.github.raj_diwate.lb.metrics.MetricsRegistry;
import io.github.raj_diwate.lb.proxy.BackendTransport;
import io.github.raj_diwate.lb.proxy.HttpClientTransport;
import io.github.raj_diwate.lb.proxy.PoolBackendSelector;
import io.github.raj_diwate.lb.proxy.ProxyHandler;
import io.github.raj_diwate.lb.proxy.ProxyServer;
import io.github.raj_diwate.lb.proxy.RetryExecutor;
import io.github.raj_diwate.lb.sticky.StickyBackendSelector;
import io.github.raj_diwate.lb.sticky.StickySessions;
import io.github.raj_diwate.lb.strategy.LoadBalancingStrategy;
import io.github.raj_diwate.lb.strategy.StrategyFactory;
import io.github.raj_diwate.lb.util.Ticker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Builds and owns every component, and starts/stops them in the right order.
 *
 * <pre>
 *   client ─▶ ProxyServer ─▶ ProxyHandler ─▶ RetryExecutor ─▶ StickyBackendSelector
 *                                                 │                 └─▶ PoolBackendSelector ─▶ strategy
 *                                                 └─▶ HttpClientTransport ─▶ backend
 *   ActiveHealthChecker, ConfigWatcher, AdminServer run alongside.
 * </pre>
 */
public final class LoadBalancer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LoadBalancer.class);

    private final LbOptions options;
    private final Ticker ticker;
    private final BackendPool pool;
    private final PoolBackendSelector selector;
    private final StickySessions sticky;
    private final RetryExecutor retryExecutor;
    private final BackendTransport transport;
    private final BackendTransport healthTransport;
    private final ActiveHealthChecker healthChecker;
    private final ProxyServer proxyServer;
    private final MetricsRegistry metrics;
    private final SlowStart slowStart;
    private final AdminServer adminServer; // null when disabled

    /** Backends being drained because config/admin removed them; removal is cancellable. */
    private final Set<Backend> pendingRemoval = ConcurrentHashMap.newKeySet();
    private volatile Duration drainTimeout;
    private volatile String adminToken;

    // Set only when started from a config file.
    private volatile Path configPath;
    private volatile LbConfig config;
    private ConfigWatcher watcher;

    public LoadBalancer(LbOptions options, List<BackendSpec> backends, LoadBalancingStrategy strategy)
            throws IOException {
        this(options, backends, strategy, Ticker.SYSTEM);
    }

    public LoadBalancer(LbOptions options, List<BackendSpec> backends, LoadBalancingStrategy strategy, Ticker ticker)
            throws IOException {
        this.options = options;
        this.ticker = ticker;
        this.drainTimeout = options.drainTimeout();
        this.adminToken = options.adminToken();
        this.pool = new BackendPool(backends.stream().map(this::newBackend).toList());
        this.metrics = new MetricsRegistry(ticker, 60);
        this.slowStart = new SlowStart(options.slowStart(), ticker);
        this.selector = new PoolBackendSelector(pool, strategy, slowStart);
        this.sticky = new StickySessions(options.sticky());
        this.transport = new HttpClientTransport(options.proxy().connectTimeout());
        this.healthTransport = new HttpClientTransport(options.healthCheck().timeout());
        this.healthChecker = new ActiveHealthChecker(pool, healthTransport, options.healthCheck());
        PassiveHealthTracker passive = new PassiveHealthTracker(options.serverErrorsAreFailures());
        this.retryExecutor = new RetryExecutor(new StickyBackendSelector(selector, pool, sticky), transport,
                options.proxy(), options.retry(), passive, metrics);
        ProxyServer proxy = null;
        try {
            // Binding a port is what usually fails ("Address already in use"). If it does, release
            // what was already created instead of leaking client threads.
            proxy = new ProxyServer(options.proxy().port(),
                    new ProxyHandler(retryExecutor, options.proxy(), passive, metrics, sticky));
            this.adminServer = options.adminPort() >= 0 ? new AdminServer(options.adminPort(), this) : null;
        } catch (IOException | RuntimeException e) {
            if (proxy != null) {
                proxy.close();
            }
            healthChecker.close();
            transport.close();
            healthTransport.close();
            throw e;
        }
        this.proxyServer = proxy;
    }

    /** Builds a load balancer from a parsed config. */
    public static LoadBalancer fromConfig(LbConfig config) throws IOException {
        LoadBalancer lb = new LoadBalancer(ConfigMapper.toOptions(config, null), ConfigMapper.backends(config),
                StrategyFactory.create(config.strategy()));
        lb.config = config;
        return lb;
    }

    /** Builds a load balancer from config.yaml; {@link #start()} then also watches the file. */
    public static LoadBalancer fromConfigFile(Path file) throws IOException, ConfigException {
        LoadBalancer lb = fromConfig(ConfigLoader.load(file));
        lb.configPath = file;
        return lb;
    }

    /** Creates a live backend with this load balancer's circuit breaker settings and clock. */
    public Backend newBackend(BackendSpec spec) {
        return new Backend(spec.id(), spec.url(), spec.weight(), options.circuitBreaker(), ticker);
    }

    public LoadBalancer start() throws IOException {
        healthChecker.start();
        if (adminServer != null) {
            adminServer.start();
        }
        proxyServer.start();
        if (configPath != null) {
            watcher = new ConfigWatcher(configPath, this::reloadFromFileQuietly);
            watcher.start();
        }
        return this;
    }

    // ---- runtime changes: config reload and admin API ----

    /** Re-reads the config file and applies it. Invalid files change nothing. */
    public ReloadResult reloadFromFile() throws ConfigException {
        if (configPath == null) {
            throw new IllegalStateException("Not started from a config file");
        }
        return reload(ConfigLoader.load(configPath));
    }

    private void reloadFromFileQuietly() {
        try {
            reloadFromFile();
        } catch (ConfigException e) {
            log.error("Config change rejected, keeping the current config. {}", e.getMessage());
        }
    }

    /**
     * Applies a new config. {@code synchronized}: two reloads (file watcher and admin call at
     * the same moment) must not interleave their diffs.
     */
    public synchronized ReloadResult reload(LbConfig next) {
        LbConfig current = config != null ? config : next;
        ReloadResult result = ConfigReconciler.apply(this, current, next);
        config = next;
        if (result.applied().isEmpty() && result.restartRequired().isEmpty()) {
            log.info("Config reloaded: no changes");
        } else {
            result.applied().forEach(c -> log.info("Config reload: {}", c));
            result.restartRequired().forEach(c -> log.warn("Config reload: '{}' changed but needs a restart to apply", c));
        }
        return result;
    }

    /**
     * Adds a backend at runtime. It starts in slow start: a fresh server shouldn't get a full
     * share of traffic before its caches and JIT have warmed up.
     */
    public synchronized Backend addBackend(BackendSpec spec) {
        Backend b = newBackend(spec);
        b.markRecovered();
        pool.add(b);
        log.info("Added backend {} weight {}", b, b.weight());
        return b;
    }

    /**
     * Stop sending new requests to a backend; in-flight requests finish.
     *
     * @return completes when nothing is in flight; empty if no such backend
     */
    public Optional<CompletableFuture<Void>> drain(String id) {
        return pool.find(id).map(b -> {
            log.info("Draining {} ({} in flight)", b, b.activeRequests());
            return b.startDraining();
        });
    }

    public boolean undrain(String id) {
        return pool.find(id).map(b -> {
            cancelRemoval(b);
            b.stopDraining();
            log.info("Undrained {}: back in rotation", b);
            return true;
        }).orElse(false);
    }

    /**
     * Graceful removal: drain, wait for in-flight requests (up to {@code timeout}), then remove.
     * Removes anyway when the timeout passes, so one stuck request can't block a deploy forever.
     * If the backend is re-added (config reload, undrain) before that, removal is cancelled.
     *
     * @return completes with true if it drained cleanly, false if it timed out; empty if no such backend
     */
    public Optional<CompletableFuture<Boolean>> drainAndRemove(String id, Duration timeout) {
        Optional<Backend> found = pool.find(id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Backend b = found.get();
        pendingRemoval.add(b);
        log.info("Draining {} for removal ({} in flight)", b, b.activeRequests());
        return Optional.of(b.startDraining()
                .thenApply(v -> true)
                .completeOnTimeout(false, timeout.toMillis(), TimeUnit.MILLISECONDS)
                .thenApply(clean -> {
                    if (!pendingRemoval.remove(b)) {
                        log.info("Removal of {} was cancelled", b.id());
                        return clean;
                    }
                    pool.removeExact(b); // exact instance: never a same-id replacement
                    if (clean) {
                        log.info("Removed {} after draining", b.id());
                    } else {
                        log.warn("Removed {} after drain timeout of {} ms with requests still in flight",
                                b.id(), timeout.toMillis());
                    }
                    return clean;
                }));
    }

    public boolean isPendingRemoval(Backend b) {
        return pendingRemoval.contains(b);
    }

    /** @return true if a pending removal was cancelled (and the backend undrained) */
    public boolean cancelRemoval(Backend b) {
        if (pendingRemoval.remove(b)) {
            b.stopDraining();
            return true;
        }
        return false;
    }

    // ---- accessors ----

    public int port() {
        return proxyServer.port();
    }

    /** Admin port actually bound, or -1 if the admin server is disabled. */
    public int adminPort() {
        return adminServer == null ? -1 : adminServer.port();
    }

    public MetricsRegistry metrics() {
        return metrics;
    }

    public SlowStart slowStart() {
        return slowStart;
    }

    public BackendPool pool() {
        return pool;
    }

    public PoolBackendSelector selector() {
        return selector;
    }

    public RetryExecutor retryExecutor() {
        return retryExecutor;
    }

    public StickySessions sticky() {
        return sticky;
    }

    public ActiveHealthChecker healthChecker() {
        return healthChecker;
    }

    public Duration drainTimeout() {
        return drainTimeout;
    }

    public void setDrainTimeout(Duration d) {
        this.drainTimeout = d;
    }

    public String adminToken() {
        return adminToken;
    }

    public void setAdminToken(String token) {
        this.adminToken = token;
    }

    public boolean hasConfigFile() {
        return configPath != null;
    }

    /** Stop taking traffic, let in-flight requests finish (up to the grace period), then release resources. */
    public void stop(int graceSeconds) {
        if (watcher != null) {
            watcher.close();
        }
        healthChecker.close();
        proxyServer.stop(graceSeconds);
        if (adminServer != null) {
            adminServer.close(); // last, so metrics stay scrapeable while draining
        }
        transport.close();
        healthTransport.close();
    }

    @Override
    public void close() {
        stop(0);
    }
}
