package io.github.raj_diwate.lb.config;

import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.health.CircuitBreaker;
import io.github.raj_diwate.lb.testutil.TestConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Reconciliation rules: what a reload does to the running pool. No traffic needed. */
@Timeout(30)
class ReloadIT {

    private static final URI A = URI.create("http://a.internal:80");
    private static final URI B = URI.create("http://b.internal:80");
    private static final URI C = URI.create("http://c.internal:80");
    private LoadBalancer lb;

    @AfterEach
    void tearDown() {
        if (lb != null) {
            lb.close();
        }
    }

    private LoadBalancer start(TestConfig cfg) throws Exception {
        lb = LoadBalancer.fromConfig(cfg.parse()).start();
        return lb;
    }

    @Test
    void addsNewBackendsInSlowStart() throws Exception {
        start(TestConfig.create().backend("a", A, 1));

        ReloadResult r = lb.reload(TestConfig.create().backend("a", A, 1).backend("b", B, 2).parse());

        assertThat(r.applied()).anySatisfy(s -> assertThat(s).startsWith("added b"));
        Backend b = lb.pool().find("b").orElseThrow();
        assertThat(b.weight()).isEqualTo(2);
        assertThat(b.recoveredAtNanos()).isNotEqualTo(Backend.NEVER); // ramping up
    }

    @Test
    void removedBackendsAreDrainedThenRemoved() throws Exception {
        start(TestConfig.create().backend("a", A, 1).backend("b", B, 1));
        Backend b = lb.pool().find("b").orElseThrow();
        b.acquire(); // one request in flight

        lb.reload(TestConfig.create().backend("a", A, 1).parse());

        assertThat(b.isDraining()).isTrue();
        assertThat(lb.pool().find("b")).isPresent(); // still there while the request runs
        b.release();
        await().atMost(Duration.ofSeconds(2)).until(() -> lb.pool().find("b").isEmpty());
    }

    @Test
    void weightChangeKeepsTheSameLiveBackend() throws Exception {
        start(TestConfig.create().backend("a", A, 1));
        Backend before = lb.pool().find("a").orElseThrow();
        before.breaker().onFailure(); // some live state
        before.acquire();

        ReloadResult r = lb.reload(TestConfig.create().backend("a", A, 5).parse());

        Backend after = lb.pool().find("a").orElseThrow();
        assertThat(after).isSameAs(before);
        assertThat(after.weight()).isEqualTo(5);
        assertThat(after.breaker().consecutiveFailures()).isEqualTo(1); // state preserved
        assertThat(after.activeRequests()).isEqualTo(1);
        assertThat(r.applied()).containsExactly("a weight 1 -> 5");
        before.release();
    }

    @Test
    void urlChangeReplacesTheBackend() throws Exception {
        start(TestConfig.create().backend("a", A, 1));
        Backend old = lb.pool().find("a").orElseThrow();

        lb.reload(TestConfig.create().backend("a", C, 1).parse());

        Backend now = lb.pool().find("a").orElseThrow();
        assertThat(now).isNotSameAs(old);
        assertThat(now.baseUri()).isEqualTo(C);
        assertThat(lb.pool().size()).isEqualTo(1);
    }

    @Test
    void reAddingABackendCancelsItsPendingRemoval() throws Exception {
        TestConfig both = TestConfig.create().backend("a", A, 1).backend("b", B, 1);
        start(both);
        Backend b = lb.pool().find("b").orElseThrow();
        b.acquire();
        lb.reload(TestConfig.create().backend("a", A, 1).parse()); // b pending removal

        ReloadResult r = lb.reload(both.parse());                  // b is back in the file
        b.release();

        assertThat(r.applied()).contains("kept b (cancelled pending removal)");
        Thread.sleep(200);
        assertThat(lb.pool().find("b")).containsSame(b);
        assertThat(b.isDraining()).isFalse();
        assertThat(b.isEligible()).isTrue();
    }

    @Test
    void strategyRetryAndStickyAreHot() throws Exception {
        start(TestConfig.create().backend("a", A, 1));

        ReloadResult r = lb.reload(TestConfig.create().backend("a", A, 1).extra("""
                strategy: least-connections
                retry: { maxRetries: 0 }
                sticky: { mode: cookie }
                """).parse());

        assertThat(lb.selector().strategy().name()).isEqualTo("least-connections");
        assertThat(lb.retryExecutor().policy().maxRetries()).isZero();
        assertThat(lb.sticky().enabled()).isTrue();
        assertThat(r.applied()).hasSize(3);
        assertThat(r.restartRequired()).isEmpty();
    }

    @Test
    void nonReloadableChangesAreReportedNotHalfApplied() throws Exception {
        start(TestConfig.create().backend("a", A, 1));

        ReloadResult r = lb.reload(TestConfig.create().backend("a", A, 1).extra("""
                timeouts: { readMs: 1234 }
                circuitBreaker: { failureThreshold: 9 }
                """).parse());

        assertThat(r.restartRequired()).containsExactlyInAnyOrder("timeouts", "circuitBreaker");
        assertThat(r.applied()).isEmpty();
    }

    @Test
    void everyRestartOnlySectionIsReported() throws Exception {
        start(TestConfig.create().backend("a", A, 1));

        ReloadResult r = lb.reload(TestConfig.create().backend("a", A, 1)
                .server("server: { port: 0, adminPort: 0, maxRequestBodyBytes: 99 }")
                .extra("timeouts: { connectMs: 7 }").parse());
        assertThat(r.restartRequired()).containsExactlyInAnyOrder("server.maxRequestBodyBytes", "timeouts");

        // healthCheck / slowStart / ports: TestConfig fixes healthCheck and slowStart, so edit the YAML text
        String yaml = TestConfig.create().backend("a", A, 1).yaml()
                .replace("healthCheck: { enabled: false }", "healthCheck: { enabled: false, path: /ping }")
                .replace("slowStart: { durationMs: 0 }", "slowStart: { durationMs: 5 }")
                .replace("server: { port: 0, adminPort: 0 }", "server: { port: 0, adminPort: 19999 }");
        ReloadResult r2 = lb.reload(ConfigLoader.parse(yaml, "t"));
        assertThat(r2.restartRequired()).contains("healthCheck", "slowStart", "server ports");
    }

    @Test
    void drainTimeoutAndAdminTokenAreHot() throws Exception {
        start(TestConfig.create().backend("a", A, 1));

        ReloadResult r = lb.reload(TestConfig.create().backend("a", A, 1)
                .server("server: { port: 0, adminPort: 0, adminToken: rotated }")
                .extra("drain: { timeoutMs: 1234 }").parse());

        assertThat(lb.adminToken()).isEqualTo("rotated");
        assertThat(lb.drainTimeout()).isEqualTo(Duration.ofMillis(1234));
        assertThat(r.applied()).contains("admin token changed", "drain timeout -> 1234 ms");
    }

    @Test
    void trailingSlashInUrlIsNotAUrlChange() throws Exception {
        start(TestConfig.create().backend("a", A, 1));
        Backend a = lb.pool().find("a").orElseThrow();

        lb.reload(TestConfig.create().backend("a", URI.create(A + "/"), 1).parse());

        assertThat(lb.pool().find("a")).containsSame(a);
    }

    @Test
    void identicalReloadChangesNothing() throws Exception {
        TestConfig cfg = TestConfig.create().backend("a", A, 1);
        start(cfg);
        Backend a = lb.pool().find("a").orElseThrow();
        a.breaker().onFailure();

        assertThat(lb.reload(cfg.parse()).changedAnything()).isFalse();
        assertThat(lb.pool().find("a")).containsSame(a);
        assertThat(a.breaker().state()).isEqualTo(CircuitBreaker.State.CLOSED);
    }
}
