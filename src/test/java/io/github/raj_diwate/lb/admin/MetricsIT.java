package io.github.raj_diwate.lb.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.raj_diwate.lb.LbOptions;
import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.health.HealthCheckSettings;
import io.github.raj_diwate.lb.strategy.RoundRobinStrategy;
import io.github.raj_diwate.lb.testutil.TestBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.github.raj_diwate.lb.testutil.PromText.samples;
import static org.assertj.core.api.Assertions.assertThat;

/** Real traffic through the proxy, then scrape /metrics and /admin/status. */
@Timeout(30)
class MetricsIT {

    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final List<TestBackend> backends = new ArrayList<>();
    private LoadBalancer lb;

    @BeforeEach
    void setUp() throws Exception {
        List<BackendSpec> specs = new ArrayList<>();
        for (int i = 1; i <= 2; i++) {
            TestBackend b = TestBackend.start("b" + i);
            backends.add(b);
            specs.add(new BackendSpec(b.name(), b.uri(), 1));
        }
        backends.get(0).respondWith((ex, req) -> {
            TestBackend.sleep(20);
            TestBackend.text(ex, req.rawUri().startsWith("/missing") ? 404 : 200, "b1");
        });
        LbOptions options = LbOptions.defaults(0).withHealthCheck(HealthCheckSettings.disabled())
                .withSlowStart(Duration.ZERO);
        lb = new LoadBalancer(options, specs, new RoundRobinStrategy()).start();
    }

    @AfterEach
    void tearDown() {
        lb.close();
        backends.forEach(TestBackend::stop);
        client.close();
    }

    private HttpResponse<String> proxy(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> admin(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.adminPort() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void metricsReflectRealTraffic() throws Exception {
        for (int i = 0; i < 10; i++) {
            proxy("/ok");
        }
        proxy("/missing"); // b1 → 404
        proxy("/missing"); // b2 → 200 (TestBackend default)
        backends.get(1).stop();
        for (int i = 0; i < 4; i++) {
            assertThat(proxy("/ok").statusCode()).isEqualTo(200); // b2 dead, retried on b1
        }

        HttpResponse<String> resp = admin("/metrics");
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.headers().firstValue("Content-Type")).hasValue("text/plain; version=0.0.4; charset=utf-8");
        Map<String, Double> s = samples(resp.body());

        assertThat(s.get("lb_requests_total{code_class=\"2xx\"}")).isEqualTo(15.0);
        assertThat(s.get("lb_requests_total{code_class=\"4xx\"}")).isEqualTo(1.0);
        assertThat(s.get("lb_request_duration_seconds_count")).isEqualTo(16.0);
        assertThat(s.get("lb_backend_errors_total{backend=\"b2\",kind=\"connect_failed\"}")).isPositive();
        assertThat(s.get("lb_retries_total{backend=\"b2\",reason=\"connect_failed\"}")).isPositive();
        assertThat(s.get("lb_backend_responses_total{backend=\"b1\",code_class=\"4xx\"}")).isEqualTo(1.0);
        // b1 sleeps 20 ms: none of its responses land in the ≤10 ms bucket
        assertThat(s.get("lb_backend_response_seconds_bucket{backend=\"b1\",le=\"0.01\"}")).isZero();
        assertThat(s.get("lb_inflight_requests")).isZero();
    }

    @Test
    void statusReportIsUsefulJson() throws Exception {
        for (int i = 0; i < 20; i++) {
            proxy("/");
        }
        lb.drain("b2");

        HttpResponse<String> resp = admin("/admin/status");
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode root = new ObjectMapper().readTree(resp.body());

        assertThat(root.path("strategy").asText()).isEqualTo("round-robin");
        assertThat(root.path("requests").path("total").asLong()).isEqualTo(20);
        assertThat(root.path("requests").path("byStatusClass").path("2xx").asLong()).isEqualTo(20);
        assertThat(root.path("latencyMs").path("p99").isNumber()).isTrue();
        assertThat(root.path("healthyBackends").asInt()).isEqualTo(1); // b2 draining

        JsonNode b1 = root.path("backends").get(0);
        assertThat(b1.path("id").asText()).isEqualTo("b1");
        assertThat(b1.path("responses").asLong()).isEqualTo(10);
        assertThat(b1.path("latencyMs").path("p50").asDouble()).isGreaterThanOrEqualTo(19); // b1 sleeps 20 ms
        assertThat(b1.path("circuit").asText()).isEqualTo("CLOSED");
        assertThat(root.path("backends").get(1).path("draining").asBoolean()).isTrue();
    }

    @Test
    void adminEndpointsAreNotOnTheProxyPort() throws Exception {
        HttpResponse<String> viaProxy = proxy("/metrics");
        assertThat(viaProxy.headers().firstValue("X-Backend")).isPresent(); // just forwarded to a backend
        assertThat(viaProxy.body()).doesNotContain("lb_requests_total");
        assertThat(lb.adminPort()).isNotEqualTo(lb.port());
    }

    @Test
    void adminServerBasics() throws Exception {
        assertThat(admin("/health").statusCode()).isEqualTo(200);
        assertThat(admin("/nope").statusCode()).isEqualTo(404);
        HttpResponse<String> post = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + lb.adminPort() + "/metrics"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(post.statusCode()).isEqualTo(405);
    }
}
