package io.github.raj_diwate.lb.config;

import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.testutil.TestBackend;
import io.github.raj_diwate.lb.testutil.TestConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The real file watcher: edit config.yaml on disk, the running LB follows. */
@Timeout(60)
class HotReloadIT {

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final List<TestBackend> backends = new ArrayList<>();
    private LoadBalancer lb;

    @AfterEach
    void tearDown() {
        if (lb != null) {
            lb.close();
        }
        backends.forEach(TestBackend::stop);
        client.close();
    }

    private TestBackend backend(String name) throws Exception {
        TestBackend b = TestBackend.start(name);
        backends.add(b);
        return b;
    }

    private String backendFor(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString()).headers().firstValue("X-Backend").orElse("none");
    }

    /** Write like an editor does: temp file, then atomic rename over the original. */
    private void writeAtomically(Path file, String content) throws Exception {
        Path tmp = Files.writeString(dir.resolve("config.yaml.tmp"), content);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    @Test
    void savingTheFileAppliesChangesLive() throws Exception {
        TestBackend b1 = backend("b1");
        TestBackend b2 = backend("b2");
        Path file = Files.writeString(dir.resolve("config.yaml"), TestConfig.create().backend(b1).yaml());
        lb = LoadBalancer.fromConfigFile(file).start();
        assertThat(backendFor("/")).isEqualTo("b1");

        // In-place edit: add b2, switch strategy
        Files.writeString(file, TestConfig.create().backend(b1).backend(b2).extra("strategy: least-connections").yaml());
        await().atMost(Duration.ofSeconds(10)).until(() -> lb.pool().size() == 2);
        assertThat(lb.selector().strategy().name()).isEqualTo("least-connections");

        // Atomic rename (how vim/IntelliJ/k8s replace files): remove b1
        writeAtomically(file, TestConfig.create().backend(b2).yaml());
        await().atMost(Duration.ofSeconds(10)).until(() -> lb.pool().find("b1").isEmpty());
        for (int i = 0; i < 5; i++) {
            assertThat(backendFor("/")).isEqualTo("b2");
        }
    }

    @Test
    void brokenFileIsRejectedAndTheRunningConfigKeepsServing() throws Exception {
        TestBackend b1 = backend("b1");
        Path file = Files.writeString(dir.resolve("config.yaml"), TestConfig.create().backend(b1).yaml());
        lb = LoadBalancer.fromConfigFile(file).start();

        Files.writeString(file, "backends: [ { id: b1, url: \"not a url\" } ]\nstrategy: nope\n");
        Thread.sleep(1500); // give the watcher time to (not) apply it

        assertThat(lb.pool().size()).isEqualTo(1);
        assertThat(lb.pool().find("b1").orElseThrow().baseUri()).isEqualTo(b1.uri());
        assertThat(backendFor("/")).isEqualTo("b1");

        // Fixing the file is picked up normally afterwards.
        TestBackend b2 = backend("b2");
        Files.writeString(file, TestConfig.create().backend(b1).backend(b2).yaml());
        await().atMost(Duration.ofSeconds(10)).until(() -> lb.pool().size() == 2);
    }
}
