package io.github.raj_diwate.lb;

import io.github.raj_diwate.lb.testutil.TestBackend;
import io.github.raj_diwate.lb.testutil.TestConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** The entry point: argument handling, startup from a config file, and refusing to start badly. */
@Timeout(30)
class MainIT {

    @TempDir
    Path dir;

    @Test
    void startsFromConfigFileAndServes() throws Exception {
        try (TestBackend b = TestBackend.start("b1");
             HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            Path file = Files.writeString(dir.resolve("lb.yaml"), TestConfig.create().backend(b).yaml());

            LoadBalancer lb = Main.start(new String[]{"--config", file.toString()}, Map.of());
            try {
                HttpResponse<String> r = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + lb.port() + "/")).build(), HttpResponse.BodyHandlers.ofString());
                assertThat(r.statusCode()).isEqualTo(200);
                assertThat(lb.hasConfigFile()).isTrue();
            } finally {
                lb.close();
            }
        }
    }

    @Test
    void healthProbeReportsAdminHealth() throws Exception {
        try (TestBackend b = TestBackend.start("b1")) {
            Path file = Files.writeString(dir.resolve("probe.yaml"), TestConfig.create().backend(b).yaml());
            try (LoadBalancer lb = LoadBalancer.fromConfigFile(file).start()) {
                assertThat(HealthProbe.check("http://127.0.0.1:" + lb.adminPort() + "/health")).isTrue();
            }
            assertThat(HealthProbe.check("http://127.0.0.1:1/health")).isFalse(); // nothing listening
        }
    }

    @Test
    void configPathPrecedence() throws Exception {
        assertThat(Main.configPath(new String[]{"--config", "/a.yaml"}, Map.of("LB_CONFIG", "/b.yaml"))).isEqualTo("/a.yaml");
        assertThat(Main.configPath(new String[0], Map.of("LB_CONFIG", "/b.yaml"))).isEqualTo("/b.yaml");
        assertThat(Main.configPath(new String[0], Map.of())).isEqualTo("config.yaml");
    }

    @Test
    void badArgumentsAreRefused() {
        assertThat(catchThrowableOfType(Main.StartupException.class,
                () -> Main.configPath(new String[]{"--port", "1"}, Map.of())).exitCode).isEqualTo(2);
        assertThat(catchThrowableOfType(Main.StartupException.class,
                () -> Main.configPath(new String[]{"--config"}, Map.of())).getMessage()).contains("needs a path");
        Main.StartupException help = catchThrowableOfType(Main.StartupException.class,
                () -> Main.configPath(new String[]{"--help"}, Map.of()));
        assertThat(help.exitCode).isZero();
        assertThat(help.getMessage()).contains("Usage");
    }

    @Test
    void missingOrInvalidConfigRefusesToStart() throws Exception {
        Main.StartupException missing = catchThrowableOfType(Main.StartupException.class,
                () -> Main.start(new String[]{"--config", dir.resolve("nope.yaml").toString()}, Map.of()));
        assertThat(missing.getMessage()).contains("not found");

        Path bad = Files.writeString(dir.resolve("bad.yaml"), "backends: []\n");
        Main.StartupException invalid = catchThrowableOfType(Main.StartupException.class,
                () -> Main.start(new String[]{"--config", bad.toString()}, Map.of()));
        assertThat(invalid.exitCode).isEqualTo(2);
        assertThat(invalid.getMessage()).contains("at least one backend");
    }

    @Test
    void portInUseIsAClearError() throws Exception {
        try (ServerSocket taken = new ServerSocket(0)) {
            Path file = Files.writeString(dir.resolve("lb.yaml"), TestConfig.create()
                    .server("server: { port: " + taken.getLocalPort() + ", adminPort: 0 }")
                    .backend("b1", URI.create("http://127.0.0.1:1"), 1).yaml());

            Main.StartupException e = catchThrowableOfType(Main.StartupException.class,
                    () -> Main.start(new String[]{"--config", file.toString()}, Map.of()));

            assertThat(e.exitCode).isEqualTo(1);
            assertThat(e.getMessage()).contains("Cannot start");
        }
    }
}
