package io.github.raj_diwate.lb.health;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.BackendPool;
import io.github.raj_diwate.lb.proxy.BackendTransport;
import io.github.raj_diwate.lb.proxy.ForwardRequest;
import io.github.raj_diwate.lb.proxy.ForwardResponse;
import io.github.raj_diwate.lb.proxy.UpstreamFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Probes {@code GET <path>} on every backend at a fixed interval.
 *
 * <p><b>Scheduling:</b> one platform thread from a {@link ScheduledExecutorService} ticks with
 * {@code scheduleWithFixedDelay}: the next round starts {@code interval} after the previous one
 * <i>finished</i>, so rounds can never pile up if probes are slow (fixed <i>rate</i> could
 * queue overlapping rounds).
 *
 * <p><b>Parallel probes:</b> within a round, each backend is probed on its own virtual thread,
 * so one hanging backend costs at most {@code timeout} and never delays the others.
 *
 * <p><b>Separate connection pool:</b> probes use their own {@link BackendTransport}, so they are
 * never stuck queueing behind user traffic on a saturated pool. A probe answers "can a
 * fresh request get through?", not "is the user traffic connection busy?".
 *
 * <p><b>Never let the task die:</b> if a scheduled task throws, the executor silently cancels
 * all future runs and health checking stops with no error. Every round is wrapped in a
 * catch-all for that reason.
 */
public final class ActiveHealthChecker implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ActiveHealthChecker.class);

    private final BackendPool pool;
    private final BackendTransport transport;
    private final HealthCheckSettings settings;
    private final ScheduledExecutorService scheduler;

    public ActiveHealthChecker(BackendPool pool, BackendTransport transport, HealthCheckSettings settings) {
        this.pool = pool;
        this.transport = transport;
        this.settings = settings;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("health-checker").daemon(true).factory());
    }

    public void start() {
        if (!settings.enabled()) {
            log.info("Active health checks disabled");
            return;
        }
        scheduler.scheduleWithFixedDelay(this::safeRound, 0, settings.interval().toMillis(), TimeUnit.MILLISECONDS);
        log.info("Active health checks every {} ms on {} (down after {}, up after {})",
                settings.interval().toMillis(), settings.path(), settings.unhealthyThreshold(), settings.healthyThreshold());
    }

    private void safeRound() {
        try {
            checkAll();
        } catch (Throwable t) {
            log.error("Health check round failed; will retry next interval", t);
        }
    }

    /** One full round, synchronously. Public so tests can drive rounds without waiting. */
    public void checkAll() {
        List<Backend> backends = pool.all();
        try (ExecutorService probes = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Backend b : backends) {
                probes.submit(() -> check(b));
            }
        } // close() waits for every probe; each is bounded by the timeout
    }

    /** Probes one backend and records the result. */
    public void check(Backend backend) {
        String error = probe(backend);
        HealthStatus.Transition t = backend.health().record(error == null, error,
                settings.unhealthyThreshold(), settings.healthyThreshold());
        switch (t) {
            case BECAME_UNHEALTHY -> log.warn("Backend {} is now UNHEALTHY after {} failed checks (last: {})",
                    backend, settings.unhealthyThreshold(), error);
            case BECAME_HEALTHY -> {
                log.info("Backend {} is HEALTHY again after {} successful checks", backend, settings.healthyThreshold());
                backend.breaker().reset(); // probes prove it's back; give real traffic a clean slate
                backend.markRecovered();   // and start slow start
            }
            case NONE -> log.debug("Health check {} -> {}", backend.id(), error == null ? "ok" : error);
        }
    }

    /** @return null if healthy, otherwise a short reason. */
    private String probe(Backend backend) {
        ForwardRequest request = new ForwardRequest(
                backend.resolve(settings.path()), "GET",
                Map.of("User-Agent", List.of("lb-health-checker")),
                new byte[0], settings.timeout());
        try (ForwardResponse response = transport.send(request)) {
            response.body().transferTo(java.io.OutputStream.nullOutputStream()); // drain so the connection is reusable
            int status = response.status();
            return status >= 200 && status < 300 ? null : "HTTP " + status;
        } catch (IOException e) {
            return UpstreamFailure.classify(e).name().toLowerCase() + ": " + e.getClass().getSimpleName();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
