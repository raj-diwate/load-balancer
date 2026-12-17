package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.LbOptions;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.health.HealthCheckSettings;
import io.github.raj_diwate.lb.strategy.RoundRobinStrategy;
import io.github.raj_diwate.lb.testutil.TestBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end: a real {@link TestBackend}, a real {@link LoadBalancer}, real HTTP over loopback.
 */
class ProxyIT {

    private final HttpClient client = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private final List<AutoCloseable> toClose = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : toClose.reversed()) {
            c.close();
        }
        client.close();
    }

    private TestBackend backend(String name) throws Exception {
        TestBackend b = TestBackend.start(name);
        toClose.add(b);
        return b;
    }

    private LoadBalancer lb(ProxySettings settings, URI backendUri) throws Exception {
        LbOptions options = LbOptions.defaults(0).withProxy(settings).withHealthCheck(HealthCheckSettings.disabled());
        LoadBalancer lb = new LoadBalancer(options, List.of(new BackendSpec("b1", backendUri, 1)), new RoundRobinStrategy()).start();
        toClose.add(lb);
        return lb;
    }

    private LoadBalancer lb(URI backendUri) throws Exception {
        return lb(ProxySettings.defaults(0), backendUri);
    }

    private static URI url(LoadBalancer lb, String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + lb.port() + pathAndQuery);
    }

    @Test
    void forwardsMethodPathQueryHeadersAndBody() throws Exception {
        TestBackend b = backend("b1").respondWith((ex, req) -> {
            ex.getResponseHeaders().add("X-Custom-Response", "yes");
            TestBackend.text(ex, 201, "created");
        });
        LoadBalancer lb = lb(b.uri());

        HttpResponse<String> resp = client.send(HttpRequest.newBuilder(url(lb, "/api/items?x=1&name=a%20b"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"sku\":\"42\"}"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer token-123")
                .build(), HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(201);
        assertThat(resp.body()).isEqualTo("created");
        assertThat(resp.headers().firstValue("X-Custom-Response")).hasValue("yes");
        assertThat(resp.headers().firstValue("X-Backend")).hasValue("b1");

        TestBackend.Received got = b.last();
        assertThat(got.method()).isEqualTo("POST");
        assertThat(got.rawUri()).isEqualTo("/api/items?x=1&name=a%20b");
        assertThat(new String(got.body(), StandardCharsets.UTF_8)).isEqualTo("{\"sku\":\"42\"}");
        assertThat(got.header("Content-Type")).isEqualTo("application/json");
        assertThat(got.header("Authorization")).isEqualTo("Bearer token-123");
    }

    @Test
    void bodilessGetIsForwardedWithoutContentLength() throws Exception {
        TestBackend b = backend("b1");
        LoadBalancer lb = lb(b.uri());

        client.send(HttpRequest.newBuilder(url(lb, "/plain")).GET().build(), HttpResponse.BodyHandlers.discarding());

        assertThat(b.last().method()).isEqualTo("GET");
        assertThat(b.last().hasHeader("Content-Length")).isFalse();
    }

    @Test
    void addsForwardingHeadersAndPropagatesRequestId() throws Exception {
        TestBackend b = backend("b1");
        LoadBalancer lb = lb(b.uri());

        HttpResponse<String> generated = client.send(HttpRequest.newBuilder(url(lb, "/")).build(),
                HttpResponse.BodyHandlers.ofString());
        String generatedId = generated.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(b.last().header("X-Request-Id")).isEqualTo(generatedId);
        assertThat(b.last().header("X-Forwarded-For")).isEqualTo("127.0.0.1");
        assertThat(b.last().header("X-Forwarded-Proto")).isEqualTo("http");
        assertThat(b.last().header("X-Forwarded-Host")).isEqualTo("127.0.0.1:" + lb.port());

        HttpResponse<String> traced = client.send(HttpRequest.newBuilder(url(lb, "/"))
                .header("X-Request-Id", "trace-abc-1")
                .header("X-Forwarded-For", "203.0.113.5")
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(traced.headers().firstValue("X-Request-Id")).hasValue("trace-abc-1");
        assertThat(b.last().header("X-Request-Id")).isEqualTo("trace-abc-1");
        assertThat(b.last().header("X-Forwarded-For")).isEqualTo("203.0.113.5, 127.0.0.1");
    }

    /** Raw socket, because HttpClient refuses to send Connection/Keep-Alive headers itself. */
    @Test
    void stripsHopByHopHeadersFromRequest() throws Exception {
        TestBackend b = backend("b1");
        LoadBalancer lb = lb(b.uri());

        try (Socket s = new Socket("127.0.0.1", lb.port())) {
            OutputStream out = s.getOutputStream();
            out.write(("GET /raw HTTP/1.1\r\n"
                    + "Host: example.test\r\n"
                    + "Connection: close, X-Secret-Hop\r\n"
                    + "Keep-Alive: timeout=5\r\n"
                    + "TE: trailers\r\n"
                    + "Proxy-Authorization: Basic Zm9vOmJhcg==\r\n"
                    + "X-Secret-Hop: should-not-pass\r\n"
                    + "X-End-To-End: should-pass\r\n"
                    + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String statusLine = new BufferedReader(new InputStreamReader(s.getInputStream())).readLine();
            assertThat(statusLine).startsWith("HTTP/1.1 200");
        }

        TestBackend.Received got = b.last();
        assertThat(got.hasHeader("Keep-Alive")).isFalse();
        assertThat(got.hasHeader("TE")).isFalse();
        assertThat(got.hasHeader("Proxy-Authorization")).isFalse();
        assertThat(got.hasHeader("X-Secret-Hop")).isFalse();
        assertThat(got.header("X-End-To-End")).isEqualTo("should-pass");
        assertThat(got.header("X-Forwarded-Host")).isEqualTo("example.test");
    }

    @Test
    void passesThroughErrorStatusesAndMultiValueHeaders() throws Exception {
        TestBackend b = backend("b1").respondWith((ex, req) -> {
            ex.getResponseHeaders().add("Set-Cookie", "a=1");
            ex.getResponseHeaders().add("Set-Cookie", "b=2");
            TestBackend.text(ex, 404, "nope");
        });
        LoadBalancer lb = lb(b.uri());

        HttpResponse<String> resp = client.send(HttpRequest.newBuilder(url(lb, "/missing")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(404);
        assertThat(resp.body()).isEqualTo("nope");
        assertThat(resp.headers().allValues("Set-Cookie")).containsExactlyInAnyOrder("a=1", "b=2");
    }

    @Test
    void returns502WhenBackendIsDown() throws Exception {
        TestBackend b = backend("b1");
        URI deadUri = b.uri();
        b.stop(); // port now closed → connection refused
        LoadBalancer lb = lb(deadUri);

        HttpResponse<String> resp = client.send(HttpRequest.newBuilder(url(lb, "/")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(502);
        assertThat(resp.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(resp.body()).contains("\"error\":\"Bad Gateway\"").contains("could not be reached");
        assertThat(resp.headers().firstValue("X-Request-Id")).isPresent();
    }

    @Test
    void returns504WhenBackendIsTooSlow() throws Exception {
        TestBackend b = backend("b1").respondWith((ex, req) -> {
            TestBackend.sleep(2_000);
            TestBackend.text(ex, 200, "late");
        });
        LoadBalancer lb = lb(ProxySettings.defaults(0).withReadTimeout(Duration.ofMillis(300)), b.uri());

        long start = System.nanoTime();
        HttpResponse<String> resp = client.send(HttpRequest.newBuilder(url(lb, "/")).build(),
                HttpResponse.BodyHandlers.ofString());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(resp.statusCode()).isEqualTo(504);
        assertThat(resp.body()).contains("Gateway Timeout");
        assertThat(elapsedMs).isLessThan(1_500); // we gave up at ~300 ms, not after 2 s
    }

    @Test
    void rejectsOversizedBodyWith413() throws Exception {
        TestBackend b = backend("b1");
        LoadBalancer lb = lb(ProxySettings.defaults(0).withMaxRequestBodyBytes(1024), b.uri());

        HttpResponse<String> resp = client.send(HttpRequest.newBuilder(url(lb, "/upload"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[4096])).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(413);
        assertThat(b.requestCount()).isZero(); // never reached the backend
    }

    @Test
    void streamsLargeChunkedResponse() throws Exception {
        byte[] big = new byte[2 * 1024 * 1024];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) (i % 251);
        }
        TestBackend b = backend("b1").respondWith((ex, req) -> {
            ex.sendResponseHeaders(200, 0); // 0 = chunked, no Content-Length
            try (var os = ex.getResponseBody()) {
                for (int off = 0; off < big.length; off += 64 * 1024) {
                    os.write(big, off, 64 * 1024);
                }
            }
        });
        LoadBalancer lb = lb(b.uri());

        HttpResponse<byte[]> resp = client.send(HttpRequest.newBuilder(url(lb, "/big")).build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).isEqualTo(big);
    }

    @Test
    void headRequestReturnsNoBody() throws Exception {
        TestBackend b = backend("b1");
        LoadBalancer lb = lb(b.uri());

        HttpResponse<String> resp = client.send(HttpRequest.newBuilder(url(lb, "/"))
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).isEmpty();
        assertThat(b.last().method()).isEqualTo("HEAD");
    }

    /**
     * Regression test for the stage 8 finding: with Nagle's algorithm on, every small response
     * waited ~40 ms for a delayed ACK (median 44 ms instead of ~1 ms).
     */
    @Test
    void sequentialRequestsAreNotDelayedByNagle() throws Exception {
        assertThat(System.getProperty(io.github.raj_diwate.lb.util.NetworkDefaults.NODELAY)).isEqualTo("true");
        TestBackend b = backend("b1");
        LoadBalancer lb = lb(b.uri());
        for (int i = 0; i < 50; i++) { // warm up JIT and connections
            client.send(HttpRequest.newBuilder(url(lb, "/w")).build(), HttpResponse.BodyHandlers.discarding());
        }

        long[] micros = new long[100];
        for (int i = 0; i < micros.length; i++) {
            long t = System.nanoTime();
            client.send(HttpRequest.newBuilder(url(lb, "/n")).build(), HttpResponse.BodyHandlers.ofString());
            micros[i] = (System.nanoTime() - t) / 1_000;
        }
        java.util.Arrays.sort(micros);

        assertThat(micros[50]).as("median latency in µs").isLessThan(20_000); // Nagle: ~40-44 ms
    }

    @Test
    void reusesPooledKeepAliveConnectionToBackend() throws Exception {
        TestBackend b = backend("b1");
        LoadBalancer lb = lb(b.uri());

        for (int i = 0; i < 20; i++) {
            HttpResponse<String> r = client.send(HttpRequest.newBuilder(url(lb, "/ping")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(200);
        }

        // 20 sequential requests, but only one TCP connection from LB to backend.
        assertThat(b.requestCount()).isEqualTo(20);
        assertThat(b.remotePorts()).hasSize(1);
    }

    @Test
    void handlesManyConcurrentRequestsOnVirtualThreads() throws Exception {
        TestBackend b = backend("b1").respondWith((ex, req) -> {
            TestBackend.sleep(50); // every request waits, so they must overlap to finish quickly
            TestBackend.text(ex, 200, "ok");
        });
        LoadBalancer lb = lb(b.uri());

        int n = 500;
        long start = System.nanoTime();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                results.add(pool.submit(() -> {
                    HttpResponse<String> r = client.send(HttpRequest.newBuilder(url(lb, "/c")).build(),
                            HttpResponse.BodyHandlers.ofString());
                    // On failure, say why (the LB's JSON error explains it), not just "502".
                    assertThat(r.statusCode()).as("response body: %s", r.body()).isEqualTo(200);
                    return r.statusCode();
                }));
            }
            for (Future<Integer> f : results) {
                f.get();
            }
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(b.requestCount()).isEqualTo(n);
        // Sequentially this would take 500 × 50 ms = 25 s.
        assertThat(elapsedMs).isLessThan(10_000);
    }
}
