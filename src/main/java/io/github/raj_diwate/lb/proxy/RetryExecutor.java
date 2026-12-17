package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.health.PassiveHealthTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Sends a request to a backend, and to another one if that fails and a retry is safe.
 *
 * <pre>
 *   attempt 1 ──▶ b2: connection refused ──(safe to retry: request never sent)──▶
 *   attempt 2 ──▶ b3: 200 OK ──▶ stream to client
 * </pre>
 *
 * Rules:
 * <ul>
 *   <li>Each attempt goes to a backend this request hasn't tried yet (retrying the same broken
 *       server rarely helps, and it would double the load on it).</li>
 *   <li>Transport failures are retried per {@link RetryPolicy#mayRetry(RequestContext, UpstreamFailure)}.</li>
 *   <li>A 502/503/504 <i>response</i> on an idempotent request is retried elsewhere. If no other
 *       backend is available, the client gets that backend's real response rather than a
 *       made-up error, since it's the most accurate answer we have.</li>
 *   <li>Every outcome feeds the passive health tracker, so failures during retries also count
 *       against the backend that caused them.</li>
 *   <li>No backoff between attempts: they go to <i>different</i> servers, so waiting buys
 *       nothing and only adds latency. Worst-case latency is (1 + maxRetries) × read timeout.</li>
 * </ul>
 */
public final class RetryExecutor {

    private static final Logger log = LoggerFactory.getLogger(RetryExecutor.class);

    private final BackendSelector selector;
    private final BackendTransport transport;
    private final ProxySettings settings;
    private volatile RetryPolicy policy; // hot-reloadable
    private final PassiveHealthTracker passive;
    private final ProxyMetrics metrics;

    public RetryExecutor(BackendSelector selector, BackendTransport transport, ProxySettings settings,
                         RetryPolicy policy, PassiveHealthTracker passive, ProxyMetrics metrics) {
        this.selector = selector;
        this.transport = transport;
        this.settings = settings;
        this.policy = policy;
        this.passive = passive;
        this.metrics = metrics;
    }

    public void setPolicy(RetryPolicy policy) {
        this.policy = policy;
    }

    public RetryPolicy policy() {
        return policy;
    }

    public ForwardResult execute(RequestContext ctx) throws InterruptedException {
        RetryPolicy policy = this.policy; // one consistent policy for the whole request
        Set<Backend> tried = new HashSet<>();
        ForwardResult.Success heldResponse = null; // a retryable 5xx kept in case nobody else can answer
        ForwardResult.Failure lastFailure = null;
        IOException lastError = null;
        int maxAttempts = 1 + policy.maxRetries();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Optional<Backend> chosen = selector.select(ctx, tried);
            if (chosen.isEmpty()) {
                if (heldResponse != null) {
                    return heldResponse;
                }
                if (lastFailure != null) {
                    // A retry was allowed but there was nowhere else to go: this becomes the
                    // client's 502/504, so it must be visible at WARN like any other final failure.
                    log.warn("[{}] {} {} failed on {} ({}), no other backend to retry on",
                            ctx.requestId(), ctx.method(), ctx.rawPath(), lastFailure.backendId(),
                            lastError != null ? lastError.toString() : lastFailure.message());
                    return lastFailure;
                }
                metrics.onNoBackend();
                return ForwardResult.Failure.noBackend(attempt - 1);
            }
            if (heldResponse != null) {
                closeQuietly(heldResponse); // another backend will answer instead
                heldResponse = null;
            }
            Backend backend = chosen.get(); // in-flight slot already acquired by the selector
            tried.add(backend);
            boolean last = attempt == maxAttempts;

            ForwardResponse response;
            long sentAt = System.nanoTime();
            try {
                response = transport.send(toBackendRequest(ctx, backend));
            } catch (IOException e) {
                backend.release();
                lastError = e;
                UpstreamFailure failure = UpstreamFailure.classify(e);
                passive.onError(backend, failure);
                metrics.onUpstreamError(backend, failure);
                lastFailure = ForwardResult.Failure.upstream(failure, backend, attempt);
                if (!last && policy.mayRetry(ctx, failure)) {
                    log.info("[{}] {} {} failed on {} ({}), retrying on another backend",
                            ctx.requestId(), ctx.method(), ctx.rawPath(), backend.id(), failure);
                    metrics.onRetry(backend, failure.name().toLowerCase(java.util.Locale.ROOT));
                    continue;
                }
                log.warn("[{}] {} {} failed on {}: {} ({}), not retrying{}", ctx.requestId(), ctx.method(),
                        ctx.rawPath(), backend.id(), failure, e.toString(),
                        policy.mayRetry(ctx, failure) ? " (retries exhausted)" : " (unsafe: " + ctx.method() + ")");
                return lastFailure;
            } catch (InterruptedException | RuntimeException e) {
                backend.release();
                throw e;
            }

            passive.onResponse(backend, response.status());
            metrics.onUpstreamResponse(backend, response.status(), System.nanoTime() - sentAt);
            ForwardResult.Success success = new ForwardResult.Success(backend, response, attempt);
            if (!last && policy.mayRetry(ctx, response.status())) {
                log.info("[{}] {} answered {}, retrying on another backend", ctx.requestId(), backend.id(), response.status());
                metrics.onRetry(backend, "http_" + response.status());
                heldResponse = success;
                continue;
            }
            return success;
        }
        // Loop always returns; this is only reached if maxAttempts were used up on held responses.
        return heldResponse != null ? heldResponse : lastFailure;
    }

    private ForwardRequest toBackendRequest(RequestContext ctx, Backend backend) {
        return new ForwardRequest(
                backend.resolve(ctx.pathAndQuery()),
                ctx.method(),
                HeaderPolicy.forwardRequestHeaders(ctx.headers(), ctx),
                ctx.body(),
                settings.readTimeout());
    }

    private static void closeQuietly(ForwardResult.Success s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // discarding this response anyway
        }
    }
}
