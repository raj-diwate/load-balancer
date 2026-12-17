package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.LbOptions;
import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.backend.BackendSpec;
import io.github.raj_diwate.lb.health.HealthCheckSettings;
import io.github.raj_diwate.lb.health.PassiveHealthTracker;
import io.github.raj_diwate.lb.sticky.StickySessions;
import io.github.raj_diwate.lb.sticky.StickySettings;
import io.github.raj_diwate.lb.strategy.RoundRobinStrategy;
import io.github.raj_diwate.lb.testutil.TestBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Less common paths: proxy bugs, HEAD errors, empty bodies, DELETE/OPTIONS. */
@Timeout(30)
class ProxyEdgeCasesIT {

    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final List<AutoCloseable> toClose = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable c : toClose.reversed()) {
            c.close();
        }
        client.close();
    }

    private HttpResponse<String> send(int port, String method, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    private LoadBalancer lb(TestBackend b) throws Exception {
        LoadBalancer lb = new LoadBalancer(LbOptions.defaults(0).withHealthCheck(HealthCheckSettings.disabled()),
                List.of(new BackendSpec(b.name(), b.uri(), 1)), new RoundRobinStrategy()).start();
        toClose.add(lb);
        return lb;
    }

    /** A bug inside the proxy must still produce a response, and must not take the server down. */
    @Test
    void unexpectedExceptionBecomes500AndServerKeepsServing() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        BackendSelector buggy = (ctx, excluded) -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("bug in a strategy");
            }
            return java.util.Optional.empty();
        };
        HttpClientTransport transport = new HttpClientTransport(java.time.Duration.ofSeconds(1));
        toClose.add(transport);
        ProxySettings settings = ProxySettings.defaults(0);
        PassiveHealthTracker passive = new PassiveHealthTracker(true);
        RetryExecutor exec = new RetryExecutor(buggy, transport, settings, RetryPolicy.defaults(), passive, ProxyMetrics.NOOP);
        ProxyServer server = new ProxyServer(0, new ProxyHandler(exec, settings, passive, ProxyMetrics.NOOP,
                new StickySessions(StickySettings.none())));
        server.start();
        toClose.add(server);

        HttpResponse<String> first = send(server.port(), "GET", "/");
        assertThat(first.statusCode()).isEqualTo(500);
        assertThat(first.body()).contains("Unexpected proxy error").doesNotContain("bug in a strategy"); // no internals leaked
        assertThat(first.headers().firstValue("X-Request-Id")).isPresent();

        assertThat(send(server.port(), "GET", "/").statusCode()).isEqualTo(503); // still alive
    }

    @Test
    void headErrorHasNoBody() throws Exception {
        TestBackend b = TestBackend.start("b1");
        toClose.add(b);
        LoadBalancer lb = lb(b);
        lb.drain("b1");

        HttpResponse<String> r = send(lb.port(), "HEAD", "/");

        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(r.body()).isEmpty();
    }

    @Test
    void emptyBodyWithContentLengthZero() throws Exception {
        TestBackend b = TestBackend.start("b1").respondWith((ex, req) -> {
            ex.getResponseHeaders().set("X-Empty", "yes");
            ex.sendResponseHeaders(200, -1); // Content-Length: 0
        });
        toClose.add(b);

        HttpResponse<String> r = send(lb(b).port(), "GET", "/");

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).isEmpty();
        assertThat(r.headers().firstValue("X-Empty")).hasValue("yes");
    }

    @Test
    void deleteAndOptionsAreForwardedAsIs() throws Exception {
        TestBackend b = TestBackend.start("b1").respondWith((ex, req) -> {
            ex.sendResponseHeaders(204, -1);
        });
        toClose.add(b);
        LoadBalancer lb = lb(b);

        assertThat(send(lb.port(), "DELETE", "/items/7").statusCode()).isEqualTo(204);
        assertThat(b.last().method()).isEqualTo("DELETE");
        assertThat(b.last().rawUri()).isEqualTo("/items/7");
        assertThat(b.last().hasHeader("Content-Length")).isFalse();

        assertThat(send(lb.port(), "OPTIONS", "/items").statusCode()).isEqualTo(204);
        assertThat(b.last().method()).isEqualTo("OPTIONS");
    }
}
