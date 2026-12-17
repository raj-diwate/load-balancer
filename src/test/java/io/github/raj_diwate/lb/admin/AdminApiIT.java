package io.github.raj_diwate.lb.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.testutil.TestBackend;
import io.github.raj_diwate.lb.testutil.TestConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Timeout(60)
class AdminApiIT {

    private static final String TOKEN = "t0ken";

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final ObjectMapper json = new ObjectMapper();
    private final List<TestBackend> backends = new ArrayList<>();
    private Path configFile;
    private LoadBalancer lb;

    @BeforeEach
    void setUp() throws Exception {
        for (int i = 1; i <= 2; i++) {
            backends.add(TestBackend.start("b" + i));
        }
        configFile = Files.writeString(dir.resolve("config.yaml"), config(backends));
        lb = LoadBalancer.fromConfigFile(configFile).start();
    }

    private static String config(List<TestBackend> list) {
        TestConfig c = TestConfig.create().server("server: { port: 0, adminPort: 0, adminToken: " + TOKEN + " }");
        list.forEach(c::backend);
        return c.yaml();
    }

    @AfterEach
    void tearDown() {
        lb.close();
        backends.forEach(TestBackend::stop);
        client.close();
    }

    private HttpResponse<String> call(String method, String path, String body, boolean withToken) throws Exception {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.adminPort() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (withToken) {
            r.header("Authorization", "Bearer " + TOKEN);
        }
        return client.send(r.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        return call(method, path, body, true);
    }

    @Test
    void mutatingCallsNeedTheTokenButReadsDoNot() throws Exception {
        assertThat(call("POST", "/admin/backends/b1/drain", null, false).statusCode()).isEqualTo(401);
        HttpResponse<String> wrong = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + lb.adminPort() + "/admin/backends/b1/drain"))
                .header("Authorization", "Bearer nope").POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(lb.pool().find("b1").orElseThrow().isDraining()).isFalse();

        assertThat(call("GET", "/admin/backends", null, false).statusCode()).isEqualTo(200);
        assertThat(call("GET", "/metrics", null, false).statusCode()).isEqualTo(200);
    }

    @Test
    void addAndRemoveABackend() throws Exception {
        TestBackend b3 = TestBackend.start("b3");
        backends.add(b3);

        HttpResponse<String> added = call("POST", "/admin/backends",
                "{\"id\":\"b3\",\"url\":\"" + b3.uri() + "\",\"weight\":2}");
        assertThat(added.statusCode()).isEqualTo(201);
        assertThat(lb.pool().find("b3").orElseThrow().weight()).isEqualTo(2);

        assertThat(call("POST", "/admin/backends", "{\"id\":\"b3\",\"url\":\"" + b3.uri() + "\"}").statusCode())
                .isEqualTo(409);

        HttpResponse<String> removed = call("DELETE", "/admin/backends/b3", null);
        assertThat(removed.statusCode()).isEqualTo(202);
        await().atMost(Duration.ofSeconds(3)).until(() -> lb.pool().find("b3").isEmpty());
    }

    @Test
    void invalidInputIsRejectedWithDetails() throws Exception {
        HttpResponse<String> r = call("POST", "/admin/backends", "{\"id\":\"bad id\",\"url\":\"ftp://x\",\"weight\":0}");
        assertThat(r.statusCode()).isEqualTo(400);
        JsonNode details = json.readTree(r.body()).path("details");
        assertThat(details.size()).isEqualTo(3);

        assertThat(call("POST", "/admin/backends", "{not json").statusCode()).isEqualTo(400);
        assertThat(call("POST", "/admin/backends", "{\"id\":\"x\",\"url\":\"http://x\",\"colour\":1}").statusCode())
                .isEqualTo(400); // unknown field
        assertThat(call("PATCH", "/admin/backends/b1", "{\"weight\":5000}").statusCode()).isEqualTo(400);
        assertThat(call("PATCH", "/admin/backends/nope", "{\"weight\":2}").statusCode()).isEqualTo(404);
        assertThat(call("PUT", "/admin/backends/b1", "{}").statusCode()).isEqualTo(405);
    }

    @Test
    void weightDrainAndUndrain() throws Exception {
        HttpResponse<String> w = call("PATCH", "/admin/backends/b1", "{\"weight\":4}");
        assertThat(w.statusCode()).isEqualTo(200);
        assertThat(json.readTree(w.body()).path("previousWeight").asInt()).isEqualTo(1);
        assertThat(lb.pool().find("b1").orElseThrow().weight()).isEqualTo(4);

        assertThat(call("POST", "/admin/backends/b1/drain", null).statusCode()).isEqualTo(202);
        assertThat(lb.pool().find("b1").orElseThrow().isEligible()).isFalse();

        assertThat(call("POST", "/admin/backends/b1/undrain", null).statusCode()).isEqualTo(200);
        assertThat(lb.pool().find("b1").orElseThrow().isEligible()).isTrue();
    }

    @Test
    void deleteWithCustomDrainTimeout() throws Exception {
        lb.pool().find("b2").orElseThrow().acquire(); // a request that never finishes

        HttpResponse<String> r = call("DELETE", "/admin/backends/b2?timeoutMs=100", null);
        assertThat(r.statusCode()).isEqualTo(202);
        assertThat(json.readTree(r.body()).path("drainTimeoutMs").asLong()).isEqualTo(100);
        await().atMost(Duration.ofSeconds(3)).until(() -> lb.pool().find("b2").isEmpty()); // forced after timeout

        assertThat(call("DELETE", "/admin/backends/b1?timeoutMs=soon", null).statusCode()).isEqualTo(400);
    }

    @Test
    void routingEdges() throws Exception {
        assertThat(call("POST", "/admin/status", null).statusCode()).isEqualTo(405);
        assertThat(call("GET", "/admin/reload", null).statusCode()).isEqualTo(405);
        assertThat(call("PUT", "/admin/backends", null).statusCode()).isEqualTo(405);
        assertThat(call("POST", "/admin/backends/b1/explode", null).statusCode()).isEqualTo(404);
        assertThat(call("GET", "/admin/backends/b1/drain", null).statusCode()).isEqualTo(405);
        assertThat(call("POST", "/admin/backends/b1/drain/x", null).statusCode()).isEqualTo(404);
        assertThat(call("POST", "/admin/backends", "").statusCode()).isEqualTo(400); // empty body

        HttpResponse<String> head = call("HEAD", "/metrics", null);
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(head.body()).isEmpty();
    }

    @Test
    void tokenRotatedByReloadTakesEffectImmediately() throws Exception {
        Files.writeString(configFile, config(backends).replace("adminToken: " + TOKEN, "adminToken: rotated"));
        assertThat(call("POST", "/admin/reload", null).statusCode()).isEqualTo(200);

        assertThat(call("POST", "/admin/backends/b1/drain", null).statusCode()).isEqualTo(401); // old token
        HttpResponse<String> ok = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + lb.adminPort() + "/admin/backends/b1/drain"))
                .header("Authorization", "Bearer rotated").POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ok.statusCode()).isEqualTo(202);
    }

    @Test
    void reloadWithoutConfigFileIsAConflict() throws Exception {
        try (LoadBalancer noFile = LoadBalancer.fromConfig(io.github.raj_diwate.lb.config.ConfigLoader.parse(
                TestConfig.create().backend(backends.get(0)).yaml(), "t")).start()) {
            HttpResponse<String> r = client.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + noFile.adminPort() + "/admin/reload"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(409);
        }
    }

    @Test
    void reloadEndpointAppliesFileOrExplainsWhyNot() throws Exception {
        TestBackend b3 = TestBackend.start("b3");
        backends.add(b3);
        String good = config(backends);

        Files.writeString(configFile, "strategy: nope\nbackends: []\n");
        HttpResponse<String> bad = call("POST", "/admin/reload", null);
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(json.readTree(bad.body()).path("details").toString()).contains("Unknown strategy").contains("at least one");
        assertThat(lb.pool().size()).isEqualTo(2); // unchanged

        Files.writeString(configFile, good);
        HttpResponse<String> ok = call("POST", "/admin/reload", null);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(json.readTree(ok.body()).path("applied").toString()).contains("added b3");
        assertThat(lb.pool().size()).isEqualTo(3);
    }
}
