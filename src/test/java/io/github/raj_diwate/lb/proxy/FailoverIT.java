package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.LbOptions;
import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.health.HealthCheckSettings;
import io.github.raj_diwate.lb.strategy.RoundRobinStrategy;
import io.github.raj_diwate.lb.testutil.TestBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Retries, mid-request failures and draining against real backends. */
@Timeout(60)
class FailoverIT {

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

    /** No active health checks: these tests prove retries alone hide failures. */
    private void start(int n, Duration readTimeout) throws Exception {
        List<BackendSpec> specs = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            TestBackend b = TestBackend.start("b" + i);
            toClose.add(b);
            backends.add(b);
            specs.add(new BackendSpec(b.name(), b.uri(), 1));
        }
        LbOptions options = LbOptions.defaults(0)
                .withProxy(ProxySettings.defaults(0).withReadTimeout(readTimeout))
                .withHealthCheck(HealthCheckSettings.disabled())
                .withSlowStart(Duration.ZERO);
        lb = new LoadBalancer(options, specs, new RoundRobinStrategy()).start();
        toClose.add(lb);
    }

    private void start(int n) throws Exception {
        start(n, Duration.ofSeconds(5));
    }

    private HttpRequest.Builder req(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + path));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(req(path).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void getIsRetriedWhenBackendCrashesMidRequest() throws Exception {
        start(2);
        backends.get(0).respondWith(TestBackend::crash);

        for (int i = 0; i < 10; i++) {
            HttpResponse<String> r = get("/");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.headers().firstValue("X-Backend")).hasValue("b2");
        }
    }

    @Test
    void postIsNotRetriedWhenBackendCrashesMidRequest() throws Exception {
        start(2);
        backends.get(0).respondWith(TestBackend::crash);
        backends.get(1).respondWith(TestBackend::crash);

        HttpResponse<String> r = client.send(req("/orders")
                .POST(HttpRequest.BodyPublishers.ofString("{\"item\":1}")).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(r.statusCode()).isEqualTo(502);
        // Exactly one backend saw the order: it was not sent a second time.
        assertThat(backends.get(0).requestCount() + backends.get(1).requestCount()).isEqualTo(1);
    }

    @Test
    void postIsRetriedWhenBackendIsDown() throws Exception {
        start(2);
        backends.get(0).stop(); // connection refused: request never left the LB

        for (int i = 0; i < 6; i++) {
            HttpResponse<String> r = client.send(req("/orders")
                    .POST(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(200);
        }
        assertThat(backends.get(1).requestCount()).isEqualTo(6);
    }

    @Test
    void retryableStatusIsRetriedOnAnotherBackend() throws Exception {
        start(2);
        backends.get(0).respondWith((ex, req) -> TestBackend.text(ex, 503, "overloaded"));

        for (int i = 0; i < 6; i++) {
            assertThat(get("/").statusCode()).isEqualTo(200);
        }
    }

    @Test
    void timeoutOnOneBackendIsRetriedOnAnother() throws Exception {
        start(2, Duration.ofMillis(300));
        backends.get(0).respondWith((ex, req) -> {
            TestBackend.sleep(2_000);
            TestBackend.text(ex, 200, "late");
        });

        HttpResponse<String> r = get("/");

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("X-Backend")).hasValue("b2");
    }

    /** Headers already sent, then the backend dies: the client must see an error, not a "complete" truncated body. */
    @Test
    void crashMidBodyIsNotPresentedAsCompleteResponse() throws Exception {
        start(1);
        backends.get(0).respondWith(TestBackend::crashMidBody);

        assertThatThrownBy(() -> get("/")).isInstanceOf(IOException.class);
        await().atMost(Duration.ofSeconds(2)).until(() -> lb.pool().all().get(0).activeRequests() == 0);
    }

    @Test
    void stalledBodyIsCutOffAfterReadTimeout() throws Exception {
        start(1, Duration.ofMillis(300));
        backends.get(0).respondWith((ex, req) -> {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write("first part".getBytes());
            ex.getResponseBody().flush();
            TestBackend.sleep(5_000); // stall
        });

        long start = System.nanoTime();
        assertThatThrownBy(() -> get("/")).isInstanceOf(IOException.class);
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(ms).isLessThan(2_000); // cut at ~300 ms idle, not after the 5 s stall
        await().atMost(Duration.ofSeconds(2)).until(() -> lb.pool().all().get(0).activeRequests() == 0);
    }

    /** The headline demo, in miniature: kill a backend under load and nothing fails. */
    @Test
    void killingABackendUnderLoadCausesZeroFailedGets() throws Exception {
        start(3);
        AtomicInteger failures = new AtomicInteger();
        AtomicInteger ok = new AtomicInteger();

        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 600; i++) {
                int n = i;
                tasks.add(pool.submit(() -> {
                    if (n == 200) {
                        backends.get(1).stop(); // b2 dies a third of the way in
                    }
                    try {
                        if (get("/").statusCode() == 200) {
                            ok.incrementAndGet();
                        } else {
                            failures.incrementAndGet();
                        }
                    } catch (Exception e) {
                        failures.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : tasks) {
                f.get();
            }
        }

        assertThat(failures.get()).isZero();
        assertThat(ok.get()).isEqualTo(600);
    }

    @Test
    void drainingStopsNewTrafficButLetsInFlightRequestsFinish() throws Exception {
        start(2);
        backends.get(0).respondWith((ex, req) -> {
            TestBackend.sleep(800);
            TestBackend.text(ex, 200, "slow but finished");
        });

        // Round robin sends the first request to b1 (slow); start it in the background.
        CompletableFuture<HttpResponse<String>> inFlight =
                client.sendAsync(req("/").build(), HttpResponse.BodyHandlers.ofString());
        await().atMost(Duration.ofSeconds(2)).until(() -> lb.pool().find("b1").orElseThrow().activeRequests() == 1);

        CompletableFuture<Void> drained = lb.drain("b1").orElseThrow();
        assertThat(drained).isNotDone();

        for (int i = 0; i < 5; i++) {
            assertThat(get("/").headers().firstValue("X-Backend")).hasValue("b2"); // no new traffic to b1
        }

        HttpResponse<String> finished = inFlight.get(5, TimeUnit.SECONDS);
        assertThat(finished.statusCode()).isEqualTo(200);
        assertThat(finished.body()).isEqualTo("slow but finished");
        drained.get(2, TimeUnit.SECONDS); // completes once that request is done

        assertThat(lb.undrain("b1")).isTrue();
        assertThat(lb.pool().find("b1").orElseThrow().isEligible()).isTrue();
    }

    @Test
    void drainAndRemoveWaitsThenRemoves() throws Exception {
        start(2);
        backends.get(0).respondWith((ex, req) -> {
            TestBackend.sleep(500);
            TestBackend.text(ex, 200, "ok");
        });
        CompletableFuture<HttpResponse<String>> inFlight =
                client.sendAsync(req("/").build(), HttpResponse.BodyHandlers.ofString());
        await().atMost(Duration.ofSeconds(2)).until(() -> lb.pool().find("b1").orElseThrow().activeRequests() == 1);

        CompletableFuture<Boolean> removal = lb.drainAndRemove("b1", Duration.ofSeconds(5)).orElseThrow();

        assertThat(removal.get(5, TimeUnit.SECONDS)).isTrue(); // drained cleanly
        assertThat(inFlight.get().statusCode()).isEqualTo(200);
        assertThat(lb.pool().find("b1")).isEmpty();
    }

    @Test
    void drainAndRemoveGivesUpAfterTimeout() throws Exception {
        start(2);
        backends.get(0).respondWith((ex, req) -> {
            TestBackend.sleep(3_000);
            TestBackend.text(ex, 200, "too slow");
        });
        client.sendAsync(req("/").build(), HttpResponse.BodyHandlers.discarding());
        await().atMost(Duration.ofSeconds(2)).until(() -> lb.pool().find("b1").orElseThrow().activeRequests() == 1);

        boolean clean = lb.drainAndRemove("b1", Duration.ofMillis(200)).orElseThrow().get(5, TimeUnit.SECONDS);

        assertThat(clean).isFalse();
        assertThat(lb.pool().find("b1")).isEmpty();
    }

    /** A client hanging up mid-download is not the backend's fault: its circuit must stay closed. */
    @Test
    void clientDisconnectDoesNotCountAgainstBackend() throws Exception {
        start(1);
        byte[] chunk = new byte[64 * 1024];
        backends.get(0).respondWith((ex, req) -> {
            ex.sendResponseHeaders(200, 0);
            try (var os = ex.getResponseBody()) {
                for (int i = 0; i < 200; i++) { // ~12 MB, slowly
                    os.write(chunk);
                    TestBackend.sleep(5);
                }
            } catch (IOException ignored) {
                // the LB hung up on us after the client left: expected
            }
        });

        for (int i = 0; i < 8; i++) { // more than the circuit's failure threshold (5)
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", lb.port())) {
                s.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes());
                s.getInputStream().readNBytes(1024); // read a little, then hang up
            }
        }

        await().atMost(Duration.ofSeconds(5)).until(() -> lb.pool().all().get(0).activeRequests() == 0);
        assertThat(lb.pool().all().get(0).breaker().consecutiveFailures()).isZero();
        assertThat(lb.pool().all().get(0).breaker().state())
                .isEqualTo(io.github.raj_diwate.lb.health.CircuitBreaker.State.CLOSED);
    }

    @Test
    void allBackendsDrainedGives503() throws Exception {
        start(2);
        lb.drain("b1");
        lb.drain("b2");

        HttpResponse<String> r = get("/");

        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(r.body()).contains("No healthy backend available");
    }
}
