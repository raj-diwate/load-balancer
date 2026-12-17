package io.github.raj_diwate.lb.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pins down JDK HttpClient behaviour that RetryPolicy's safety depends on. Found during the
 * stage 8 load test: requests in flight on a killed backend were reported as connect failures.
 * If a future JDK changes this, these tests fail instead of retries silently becoming unsafe.
 */
@Timeout(20)
class HttpClientTransportIT {

    /** Answers one request on a keep-alive connection, then "dies" while handling the second. */
    private static final class DyingBackend implements AutoCloseable {
        final ServerSocket ss = new ServerSocket(0);
        final AtomicInteger requestsReceived = new AtomicInteger();
        final Thread thread = Thread.ofVirtual().start(this::serve);

        DyingBackend() throws IOException {
        }

        private void serve() {
            try (Socket s = ss.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
                OutputStream out = s.getOutputStream();
                readRequest(in);
                requestsReceived.incrementAndGet();
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".getBytes());
                out.flush();
                readRequest(in);
                requestsReceived.incrementAndGet();
                ss.close();            // process gone: port closed...
                s.setSoLinger(true, 0); // ...and the connection reset
            } catch (IOException ignored) {
                // test checks outcomes on the client side
            }
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + ss.getLocalPort() + "/");
        }

        @Override
        public void close() throws IOException {
            ss.close();
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static void readRequest(BufferedReader in) throws IOException {
            String l;
            int len = 0;
            while ((l = in.readLine()) != null && !l.isEmpty()) {
                if (l.toLowerCase().startsWith("content-length:")) {
                    len = Integer.parseInt(l.substring(15).trim());
                }
            }
            for (int i = 0; i < len; i++) {
                in.read();
            }
        }
    }

    private static ForwardRequest req(URI uri, String method) {
        byte[] body = method.equals("POST") ? "x".getBytes() : new byte[0];
        return new ForwardRequest(uri, method, Map.of(), body, Duration.ofSeconds(2));
    }

    @Test
    void idempotentRequestCutOffMidFlightSurfacesAsConnectFailure() throws Exception {
        try (DyingBackend backend = new DyingBackend(); HttpClientTransport t = new HttpClientTransport(Duration.ofSeconds(1))) {
            t.send(req(backend.uri(), "GET")).close();

            assertThatThrownBy(() -> t.send(req(backend.uri(), "GET"))).isInstanceOf(ConnectException.class);
            // The backend DID receive it: the JDK resent it on a new connection, which was refused.
            assertThat(backend.requestsReceived.get()).isEqualTo(2);
            assertThat(UpstreamFailure.classify(new ConnectException())).isEqualTo(UpstreamFailure.CONNECT_FAILED);
        }
    }

    @Test
    void nonIdempotentRequestCutOffMidFlightIsNotResentByTheJdk() throws Exception {
        try (DyingBackend backend = new DyingBackend(); HttpClientTransport t = new HttpClientTransport(Duration.ofSeconds(1))) {
            t.send(req(backend.uri(), "POST")).close();

            IOException e = org.assertj.core.api.Assertions.catchThrowableOfType(IOException.class,
                    () -> t.send(req(backend.uri(), "POST")));

            // Not a ConnectException: so RetryPolicy classifies it IO_ERROR and never retries the POST.
            assertThat(e).isNotInstanceOf(ConnectException.class);
            assertThat(UpstreamFailure.classify(e)).isEqualTo(UpstreamFailure.IO_ERROR);
            assertThat(RetryPolicy.defaults().mayRetry(new RequestContext("r", "1.1.1.1", "http", null, "POST",
                    "/", null, Map.of(), null, 0L), UpstreamFailure.classify(e))).isFalse();
        }
    }

    @Test
    void refusesToRunIfTheJdkWouldResendNonIdempotentRequests() {
        System.setProperty("jdk.httpclient.enableAllMethodRetry", "true");
        try {
            assertThatThrownBy(() -> new HttpClientTransport(Duration.ofSeconds(1)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("enableAllMethodRetry");
        } finally {
            System.clearProperty("jdk.httpclient.enableAllMethodRetry");
        }
    }

    @Test
    void malformedHeaderIsDroppedNotFatal() throws Exception {
        try (var backend = io.github.raj_diwate.lb.testutil.TestBackend.start("b");
             HttpClientTransport t = new HttpClientTransport(Duration.ofSeconds(1))) {
            ForwardRequest r = new ForwardRequest(backend.uri(), "GET",
                    Map.of("X-Bad", List.of("line1\r\nInjected: yes"), "X-Good", List.of("ok")), new byte[0],
                    Duration.ofSeconds(2));
            try (ForwardResponse resp = t.send(r)) {
                assertThat(resp.status()).isEqualTo(200);
            }
            assertThat(backend.last().header("X-Good")).isEqualTo("ok");
            assertThat(backend.last().hasHeader("Injected")).isFalse(); // no header injection
        }
    }
}
