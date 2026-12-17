package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.backend.Backend;

/**
 * Events the proxy reports for observability. The proxy depends on this small interface, not
 * on a metrics library, so the core stays testable and the backend (our own registry today,
 * Micrometer tomorrow) can change freely. Every method has a no-op default.
 */
public interface ProxyMetrics {

    /** A client request arrived (for the in-flight gauge). */
    default void onRequestStart() {
    }

    /**
     * A client request finished.
     *
     * @param status  status the client got (499 if the client left first)
     * @param nanos   total time as the client saw it, including streaming the body
     * @param aborted the backend broke mid-body and the connection was cut
     */
    default void onRequestEnd(int status, long nanos, boolean aborted) {
    }

    /** A backend answered an attempt with this status after {@code nanos} (time to headers). */
    default void onUpstreamResponse(Backend backend, int status, long nanos) {
    }

    /** An attempt failed at the transport level, or a body broke mid-stream. */
    default void onUpstreamError(Backend backend, UpstreamFailure failure) {
    }

    /** An attempt on {@code failed} is being retried on another backend. */
    default void onRetry(Backend failed, String reason) {
    }

    /** No backend could be selected at all: the client gets a 503 from the LB itself. */
    default void onNoBackend() {
    }

    ProxyMetrics NOOP = new ProxyMetrics() {
    };
}
