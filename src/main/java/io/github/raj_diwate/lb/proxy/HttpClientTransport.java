package io.github.raj_diwate.lb.proxy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * {@link BackendTransport} built on {@code java.net.http.HttpClient}.
 *
 * <p><b>Connection pooling:</b> a single {@code HttpClient} is shared by all requests. It keeps
 * idle HTTP/1.1 keep-alive connections per backend host and reuses them, so most requests skip
 * the TCP (and TLS) handshake. Creating a client per request would throw this away.
 *
 * <p><b>Timeouts:</b> the connect timeout is set on the client; the read timeout is set per
 * request with {@link HttpRequest.Builder#timeout}, which bounds the wait for response headers;
 * the {@link StallWatchdog} then applies the same value as an idle timeout while the body streams.
 */
public final class HttpClientTransport implements BackendTransport {

    private static final Logger log = LoggerFactory.getLogger(HttpClientTransport.class);

    /** Methods that normally carry a body; others get no body (and no Content-Length) if empty. */
    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "PATCH");

    private final ExecutorService executor;
    private final HttpClient client;
    private final StallWatchdog watchdog = new StallWatchdog();

    public HttpClientTransport(Duration connectTimeout) {
        // The JDK client silently resends an IDEMPOTENT request once if its pooled connection dies
        // before the response (and then reports a ConnectException if the resend is refused).
        // RetryPolicy relies on non-idempotent requests never being resent behind our back: with
        // this flag a POST cut off mid-flight could be resent by the JDK, surface as a "connect
        // failure", and be retried by us again. Refuse to run in that configuration.
        if (Boolean.getBoolean("jdk.httpclient.enableAllMethodRetry")) {
            throw new IllegalStateException("-Djdk.httpclient.enableAllMethodRetry=true makes the JDK resend "
                    + "non-idempotent requests (POST) on its own; that breaks the load balancer's retry-safety "
                    + "rules. Remove the flag.");
        }
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)          // what most backends speak; h2 later
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)    // a proxy passes 3xx to the client
                .proxy(HttpClient.Builder.NO_PROXY)            // never route backend traffic via system proxy
                .executor(executor)
                .build();
    }

    @Override
    public ForwardResponse send(ForwardRequest request) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(request.target())
                .timeout(request.readTimeout());
        setMethodAndBody(builder, request);

        for (Map.Entry<String, List<String>> header : request.headers().entrySet()) {
            for (String value : header.getValue()) {
                try {
                    builder.header(header.getKey(), value);
                } catch (IllegalArgumentException e) {
                    // Restricted or malformed header: skip it rather than failing the request.
                    log.debug("Dropping header {} : {}", header.getKey(), e.getMessage());
                }
            }
        }

        HttpResponse<InputStream> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        return new ForwardResponse(
                response.statusCode(),
                response.headers().map(),
                // Idle timeout on the body: headers arrived in time, now each chunk must too.
                watchdog.watch(response.body(), request.readTimeout()),
                response.headers().firstValueAsLong("content-length"));
    }

    /**
     * {@code builder.method("GET", noBody())} makes HttpClient send "Content-Length: 0" on a GET,
     * which the client never sent. The dedicated GET()/HEAD()/DELETE() builders don't, so a
     * bodiless request reaches the backend exactly as the client wrote it.
     */
    private static void setMethodAndBody(HttpRequest.Builder builder, ForwardRequest request) {
        boolean empty = request.body().length == 0;
        if (empty && !BODY_METHODS.contains(request.method())) {
            switch (request.method()) {
                case "GET" -> builder.GET();
                case "HEAD" -> builder.HEAD();
                case "DELETE" -> builder.DELETE();
                default -> builder.method(request.method(), HttpRequest.BodyPublishers.noBody());
            }
            return;
        }
        builder.method(request.method(), HttpRequest.BodyPublishers.ofByteArray(request.body()));
    }

    @Override
    public void close() {
        watchdog.close();
        client.close();     // Java 21: HttpClient is AutoCloseable
        executor.close();
    }
}
