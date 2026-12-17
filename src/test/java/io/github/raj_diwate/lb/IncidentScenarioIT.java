package io.github.raj_diwate.lb;

import io.github.raj_diwate.lb.testutil.PromText;
import io.github.raj_diwate.lb.testutil.TestBackend;
import io.github.raj_diwate.lb.testutil.TestConfig;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * One continuous incident, under constant load, with every mechanism working together:
 *
 * <ol>
 *   <li>steady state across b1, b2, b3;</li>
 *   <li>b2 crashes: retries hide it, the circuit opens and health checks take it out;</li>
 *   <li>b2 comes back on the same port: health checks restore it, slow start ramps it up;</li>
 *   <li>an operator removes b3 by editing config.yaml: it drains and leaves.</li>
 * </ol>
 * The assertion that matters: <b>not one client request fails</b> from start to finish.
 */
@Timeout(90)
class IncidentScenarioIT {

    @TempDir
    Path dir;

    /** One successful request: when it was SENT (not when the answer arrived), and who served it. */
    private record Served(long atNanos, String backend) {
    }

    @Test
    void zeroFailedRequestsThroughCrashRecoveryAndReconfiguration() throws Exception {
        TestBackend b1 = TestBackend.start("b1");
        TestBackend b2 = TestBackend.start("b2");
        TestBackend b3 = TestBackend.start("b3");
        int b2Port = b2.port();
        TestBackend b2Revived = null;

        TestConfig cfg = TestConfig.create().backend(b1).backend(b2).backend(b3)
                .healthCheck("healthCheck: { intervalMs: 200, timeoutMs: 100, unhealthyThreshold: 2, healthyThreshold: 2 }")
                .slowStart("slowStart: { durationMs: 3000 }")
                .extra("circuitBreaker: { failureThreshold: 3, openDurationMs: 1000, halfOpenMaxCalls: 2, successThreshold: 2 }\n"
                        + "drain: { timeoutMs: 3000 }");
        Path file = Files.writeString(dir.resolve("config.yaml"), cfg.yaml());
        LoadBalancer lb = LoadBalancer.fromConfigFile(file).start();

        HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
        URI target = URI.create("http://127.0.0.1:" + lb.port() + "/api");
        AtomicBoolean running = new AtomicBoolean(true);
        LongAdder ok = new LongAdder();
        Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<Served> served = new ConcurrentLinkedQueue<>();

        var load = Executors.newVirtualThreadPerTaskExecutor();
        for (int t = 0; t < 8; t++) {
            load.submit(() -> {
                while (running.get()) {
                    long sentAt = System.nanoTime();
                    try {
                        HttpResponse<String> r = client.send(HttpRequest.newBuilder(target).build(),
                                HttpResponse.BodyHandlers.ofString());
                        if (r.statusCode() == 200) {
                            ok.increment();
                            served.add(new Served(sentAt, r.headers().firstValue("X-Backend").orElse("?")));
                        } else {
                            failures.computeIfAbsent("HTTP " + r.statusCode(), k -> new AtomicInteger()).incrementAndGet();
                        }
                    } catch (Exception e) {
                        failures.computeIfAbsent(e.toString(), k -> new AtomicInteger()).incrementAndGet();
                    }
                }
            });
        }

        try {
            // 1. steady state
            Thread.sleep(1000);

            // 2. b2 crashes
            b2.stop();
            await().atMost(Duration.ofSeconds(5)).until(() -> !lb.pool().find("b2").orElseThrow().health().isHealthy());
            Thread.sleep(500);

            // 3. b2 comes back at the same address
            b2Revived = TestBackend.start("b2", b2Port);
            await().atMost(Duration.ofSeconds(5)).until(() -> lb.pool().find("b2").orElseThrow().health().isHealthy());
            long recoveredAt = System.nanoTime();
            Thread.sleep(3500); // slow start runs for 3 s

            // 4. operator removes b3 via the config file (atomic rename, as editors do)
            Path tmp = Files.writeString(dir.resolve("config.yaml.tmp"), TestConfig.create().backend(b1)
                    .backend("b2", b2Revived.uri(), 1)
                    .healthCheck("healthCheck: { intervalMs: 200, timeoutMs: 100, unhealthyThreshold: 2, healthyThreshold: 2 }")
                    .slowStart("slowStart: { durationMs: 3000 }")
                    .extra("circuitBreaker: { failureThreshold: 3, openDurationMs: 1000, halfOpenMaxCalls: 2, successThreshold: 2 }\n"
                            + "drain: { timeoutMs: 3000 }").yaml());
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            await().atMost(Duration.ofSeconds(10)).until(() -> lb.pool().find("b3").isEmpty());
            long b3RemovedAt = System.nanoTime();
            Thread.sleep(1000);

            running.set(false);
            load.close();

            // ---- the headline ----
            assertThat(failures).as("failed client requests").isEmpty();
            assertThat(ok.sum()).isGreaterThan(500);

            // ---- each mechanism did its part ----
            List<Served> all = List.copyOf(served);
            long b2InRampFirstSecond = all.stream().filter(s -> s.atNanos() > recoveredAt
                    && s.atNanos() < recoveredAt + 1_000_000_000L).filter(s -> s.backend().equals("b2")).count();
            long allInRampFirstSecond = all.stream().filter(s -> s.atNanos() > recoveredAt
                    && s.atNanos() < recoveredAt + 1_000_000_000L).count();
            long b2AfterRamp = all.stream().filter(s -> s.atNanos() > recoveredAt + 3_000_000_000L
                    && s.atNanos() < b3RemovedAt).filter(s -> s.backend().equals("b2")).count();
            long allAfterRamp = all.stream().filter(s -> s.atNanos() > recoveredAt + 3_000_000_000L
                    && s.atNanos() < b3RemovedAt).count();
            double rampShare = b2InRampFirstSecond / (double) allInRampFirstSecond;
            double fullShare = b2AfterRamp / (double) allAfterRamp;
            assertThat(rampShare).as("b2 share in first second of slow start").isLessThan(0.25);
            assertThat(fullShare).as("b2 share after ramp (fair = 0.33)").isBetween(0.25, 0.42);

            assertThat(all.stream().filter(s -> s.atNanos() > b3RemovedAt).map(Served::backend))
                    .as("requests sent after b3 was removed").doesNotContain("b3");

            Map<String, Double> m = PromText.samples(client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + lb.adminPort() + "/metrics")).build(),
                    HttpResponse.BodyHandlers.ofString()).body());
            assertThat(m.get("lb_retries_total{backend=\"b2\",reason=\"connect_failed\"}"))
                    .as("retries that hid b2's crash").isPositive();
            assertThat(m.get("lb_requests_total{code_class=\"5xx\"}")).isZero();
            assertThat(m.get("lb_backend_up{backend=\"b2\"}")).isEqualTo(1.0);

            System.out.printf("[scenario] %d requests OK, 0 failed; b2 share during ramp %.0f%%, after ramp %.0f%%; retries %.0f%n",
                    ok.sum(), rampShare * 100, fullShare * 100,
                    m.get("lb_retries_total{backend=\"b2\",reason=\"connect_failed\"}"));
        } finally {
            running.set(false);
            load.close();
            lb.close();
            client.close();
            b1.stop();
            b3.stop();
            if (b2Revived != null) {
                b2Revived.stop();
            }
        }
    }
}
