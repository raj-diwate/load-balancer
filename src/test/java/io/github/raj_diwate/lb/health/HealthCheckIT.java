package io.github.raj_diwate.lb.health;

import io.github.raj_diwate.lb.LbOptions;
import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.strategy.RoundRobinStrategy;
import io.github.raj_diwate.lb.testutil.TestBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Active and passive health checking with real backends and the real scheduler. */
class HealthCheckIT {

    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final List<AutoCloseable> toClose = new ArrayList<>();
    private final List<TestBackend> backends = new ArrayList<>();
    private LoadBalancer lb;

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : toClose.reversed()) {
            c.close();
        }
        client.close();
    }

    /** Fast settings so tests finish quickly: probe every 100 ms, down after 2 fails, up after 2 passes. */
    private void start(int n, HealthCheckSettings health, CircuitBreakerSettings cb) throws Exception {
        List<BackendSpec> specs = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            TestBackend b = TestBackend.start("b" + i);
            toClose.add(b);
            backends.add(b);
            specs.add(new BackendSpec(b.name(), b.uri(), 1));
        }
        LbOptions options = LbOptions.defaults(0)
                .withHealthCheck(health)
                .withCircuitBreaker(cb)
                .withSlowStart(Duration.ZERO);
        lb = new LoadBalancer(options, specs, new RoundRobinStrategy()).start();
        toClose.add(lb);
    }

    private static HealthCheckSettings fastChecks() {
        return new HealthCheckSettings(true, "/health", Duration.ofMillis(100), Duration.ofMillis(80), 2, 2);
    }

    private Backend live(String id) {
        return lb.pool().find(id).orElseThrow();
    }

    private HttpResponse<String> get() throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + "/")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void send(int n) throws Exception {
        for (int i = 0; i < n; i++) {
            get();
        }
    }

    @Test
    void activeCheckTakesFailingBackendOutAndPutsItBack() throws Exception {
        start(3, fastChecks(), CircuitBreakerSettings.defaults());
        TestBackend b2 = backends.get(1);

        b2.healthStatus(503);
        await().atMost(Duration.ofSeconds(3)).until(() -> !live("b2").health().isHealthy());

        int before = b2.requestCount();
        send(30);
        assertThat(b2.requestCount()).isEqualTo(before); // got nothing while unhealthy

        b2.healthStatus(200);
        await().atMost(Duration.ofSeconds(3)).until(() -> live("b2").health().isHealthy());

        send(30);
        assertThat(b2.requestCount()).isEqualTo(before + 10); // back in rotation
    }

    @Test
    void activeCheckDetectsDeadBackend() throws Exception {
        start(2, fastChecks(), CircuitBreakerSettings.defaults());

        backends.get(0).stop(); // connection refused from now on

        await().atMost(Duration.ofSeconds(3)).until(() -> !live("b1").health().isHealthy());
        assertThat(live("b1").health().lastError()).startsWith("connect_failed");
        for (int i = 0; i < 10; i++) {
            assertThat(get().statusCode()).isEqualTo(200); // all traffic goes to b2
        }
    }

    @Test
    void probeTimeoutCountsAsFailure() throws Exception {
        start(2, fastChecks(), CircuitBreakerSettings.defaults());

        backends.get(0).healthDelayMs(500); // longer than the 80 ms probe timeout

        await().atMost(Duration.ofSeconds(3)).until(() -> !live("b1").health().isHealthy());
        assertThat(live("b1").health().lastError()).startsWith("timeout");
    }

    /**
     * b1 passes health checks (its /health is fine) but every real request returns 500.
     * Only passive checking can catch this: the circuit opens after 3 failures.
     */
    @Test
    void passiveCheckOpensCircuitOnRealTrafficFailures() throws Exception {
        start(3, HealthCheckSettings.disabled(), new CircuitBreakerSettings(3, Duration.ofSeconds(30), 1, 1));
        TestBackend b1 = backends.get(0);
        b1.respondWith((ex, req) -> TestBackend.text(ex, 500, "broken"));

        send(60);

        // Round robin hit b1 on requests 1, 4, 7; the third failure opened the circuit.
        assertThat(b1.requestCount()).isEqualTo(3);
        assertThat(live("b1").breaker().state()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(backends.get(1).requestCount() + backends.get(2).requestCount()).isEqualTo(57);
    }

    @Test
    void openCircuitRecoversThroughHalfOpenTrials() throws Exception {
        start(2, HealthCheckSettings.disabled(), new CircuitBreakerSettings(2, Duration.ofMillis(300), 2, 2));
        TestBackend b1 = backends.get(0);
        b1.respondWith((ex, req) -> TestBackend.text(ex, 500, "broken"));
        send(10);
        assertThat(live("b1").breaker().state()).isEqualTo(CircuitBreaker.State.OPEN);

        b1.respondWith((ex, req) -> TestBackend.text(ex, 200, "fixed"));
        Thread.sleep(350); // let the open period expire
        send(10);

        assertThat(live("b1").breaker().state()).isEqualTo(CircuitBreaker.State.CLOSED);
        int before = b1.requestCount();
        send(10);
        assertThat(b1.requestCount()).isEqualTo(before + 5); // full share again
    }

    @Test
    void allBackendsDownGives503() throws Exception {
        start(2, fastChecks(), CircuitBreakerSettings.defaults());
        backends.forEach(b -> b.healthStatus(503));

        await().atMost(Duration.ofSeconds(3)).until(() -> lb.pool().eligible().isEmpty());

        HttpResponse<String> resp = get();
        assertThat(resp.statusCode()).isEqualTo(503);
        assertThat(resp.body()).contains("No healthy backend available");
        assertThat(resp.headers().firstValue("Retry-After")).hasValue("1");
    }

    /**
     * If a scheduled task throws, ScheduledExecutorService silently cancels all future runs.
     * The checker must survive a failing round and keep checking.
     */
    @Test
    void aFailingRoundDoesNotStopHealthChecking() throws Exception {
        TestBackend b = TestBackend.start("b1");
        toClose.add(b);
        Backend backend = new Backend("b1", b.uri());
        io.github.raj_diwate.lb.backend.BackendPool pool = org.mockito.Mockito.mock(io.github.raj_diwate.lb.backend.BackendPool.class);
        org.mockito.Mockito.when(pool.all())
                .thenThrow(new IllegalStateException("boom"))
                .thenReturn(List.of(backend));
        try (var transport = new io.github.raj_diwate.lb.proxy.HttpClientTransport(Duration.ofSeconds(1));
             var checker = new ActiveHealthChecker(pool, transport, fastChecks())) {
            checker.start();
            await().atMost(Duration.ofSeconds(3)).until(() -> b.healthCheckCount() >= 3);
        }
    }

    @Test
    void healthChecksRunRepeatedlyOnEveryBackend() throws Exception {
        start(3, fastChecks(), CircuitBreakerSettings.defaults());

        await().atMost(Duration.ofSeconds(3)).until(() ->
                backends.stream().allMatch(b -> b.healthCheckCount() >= 5));
    }
}
