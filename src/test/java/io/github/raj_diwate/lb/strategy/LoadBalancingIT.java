package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.LbOptions;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.health.HealthCheckSettings;
import io.github.raj_diwate.lb.testutil.TestBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** Strategies working through the real proxy against real backends. */
class LoadBalancingIT {

    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final List<AutoCloseable> toClose = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : toClose.reversed()) {
            c.close();
        }
        client.close();
    }

    private List<TestBackend> startBackends(int n) throws Exception {
        List<TestBackend> out = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            TestBackend b = TestBackend.start("b" + i);
            toClose.add(b);
            out.add(b);
        }
        return out;
    }

    private LoadBalancer lb(List<TestBackend> tbs, int[] weights, LoadBalancingStrategy strategy) throws Exception {
        List<BackendSpec> backends = new ArrayList<>();
        for (int i = 0; i < tbs.size(); i++) {
            backends.add(new BackendSpec(tbs.get(i).name(), tbs.get(i).uri(), weights == null ? 1 : weights[i]));
        }
        LbOptions options = LbOptions.defaults(0).withHealthCheck(HealthCheckSettings.disabled());
        LoadBalancer lb = new LoadBalancer(options, backends, strategy).start();
        toClose.add(lb);
        return lb;
    }

    private String get(LoadBalancer lb, String path) throws Exception {
        HttpResponse<String> r = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        return r.headers().firstValue("X-Backend").orElseThrow();
    }

    @Test
    void roundRobinSpreadsEvenly() throws Exception {
        List<TestBackend> tbs = startBackends(3);
        LoadBalancer lb = lb(tbs, null, new RoundRobinStrategy());

        for (int i = 0; i < 30; i++) {
            get(lb, "/");
        }

        assertThat(tbs).allSatisfy(b -> assertThat(b.requestCount()).isEqualTo(10));
    }

    @Test
    void weightedRoundRobinFollowsWeights() throws Exception {
        List<TestBackend> tbs = startBackends(3);
        LoadBalancer lb = lb(tbs, new int[]{3, 1, 1}, new WeightedRoundRobinStrategy());

        for (int i = 0; i < 50; i++) {
            get(lb, "/");
        }

        assertThat(tbs.get(0).requestCount()).isEqualTo(30);
        assertThat(tbs.get(1).requestCount()).isEqualTo(10);
        assertThat(tbs.get(2).requestCount()).isEqualTo(10);
    }

    @Test
    void consistentHashPinsAClientToOneBackend() throws Exception {
        List<TestBackend> tbs = startBackends(3);
        LoadBalancer lb = lb(tbs, null, new ConsistentHashStrategy());

        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            seen.add(get(lb, "/"));
        }

        assertThat(seen).hasSize(1); // all requests come from 127.0.0.1
    }

    /**
     * b1 is slow (300 ms per request), b2 and b3 are fast. Under concurrent load, round robin
     * would still give b1 a third of the traffic; least connections sees requests piling up on
     * b1 and sends it far less.
     */
    @Test
    void leastConnectionsRoutesAroundASlowBackend() throws Exception {
        List<TestBackend> tbs = startBackends(3);
        tbs.get(0).respondWith((ex, req) -> {
            TestBackend.sleep(300);
            TestBackend.text(ex, 200, "slow");
        });
        tbs.get(1).respondWith((ex, req) -> {
            TestBackend.sleep(5);
            TestBackend.text(ex, 200, "fast");
        });
        tbs.get(2).respondWith((ex, req) -> {
            TestBackend.sleep(5);
            TestBackend.text(ex, 200, "fast");
        });
        LoadBalancer lb = lb(tbs, null, new LeastConnectionsStrategy());

        int total = 300;
        try (var pool = Executors.newFixedThreadPool(10)) { // 10 concurrent clients
            for (int i = 0; i < total; i++) {
                pool.submit(() -> get(lb, "/"));
            }
        }

        int slow = tbs.get(0).requestCount();
        assertThat(slow + tbs.get(1).requestCount() + tbs.get(2).requestCount()).isEqualTo(total);
        assertThat(slow).isLessThan(total / 6); // round robin would give it 100
        // And the in-flight counters all came back to zero.
        assertThat(lb.pool().all()).allSatisfy(b -> assertThat(b.activeRequests()).isZero());
    }

    @Test
    void activeCountReturnsToZeroEvenWhenBackendFails() throws Exception {
        List<TestBackend> tbs = startBackends(1);
        LoadBalancer lb = lb(tbs, null, new LeastConnectionsStrategy());
        tbs.get(0).stop();

        for (int i = 0; i < 5; i++) {
            client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + "/")).build(),
                    HttpResponse.BodyHandlers.discarding());
        }

        assertThat(lb.pool().all().get(0).activeRequests()).isZero();
    }

    @Test
    void strategyCanBeSwappedAtRuntime() throws Exception {
        List<TestBackend> tbs = startBackends(2);
        LoadBalancer lb = lb(tbs, null, new ConsistentHashStrategy());
        for (int i = 0; i < 10; i++) {
            get(lb, "/");
        }
        assertThat(tbs).filteredOn(b -> b.requestCount() == 10).hasSize(1);

        lb.selector().setStrategy(new RoundRobinStrategy());
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 4; i++) {
            seen.add(get(lb, "/"));
        }

        assertThat(seen).containsExactlyInAnyOrder("b1", "b2");
    }
}
