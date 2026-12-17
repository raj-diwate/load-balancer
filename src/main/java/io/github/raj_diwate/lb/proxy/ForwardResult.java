package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.backend.Backend;

import java.io.IOException;

/** What {@link RetryExecutor} hands back to the handler: a response to stream, or an error to send. */
public sealed interface ForwardResult permits ForwardResult.Success, ForwardResult.Failure {

    /** Total backend attempts made (1 = no retries). */
    int attempts();

    /**
     * A backend answered. The handler streams {@code response} to the client and then closes
     * this result, which closes the response and releases the backend's in-flight slot.
     */
    record Success(Backend backend, ForwardResponse response, int attempts) implements ForwardResult, AutoCloseable {
        @Override
        public void close() throws IOException {
            try {
                response.close();
            } finally {
                backend.release();
            }
        }
    }

    /**
     * No usable response: the handler sends an error with this status.
     *
     * @param backendId last backend tried, or "-" if none could be selected
     */
    record Failure(int status, String error, String message, String backendId, int attempts) implements ForwardResult {

        static Failure noBackend(int attempts) {
            return new Failure(503, "Service Unavailable", "No healthy backend available", "-", attempts);
        }

        static Failure upstream(UpstreamFailure f, Backend b, int attempts) {
            String what = switch (f) {
                case CONNECT_FAILED -> "could not be reached";
                case TIMEOUT -> "did not respond in time";
                case IO_ERROR -> "returned an invalid response or closed the connection";
            };
            String tries = attempts > 1 ? " (after " + attempts + " attempts)" : "";
            return new Failure(f.status(), f.reason(), "Backend " + b.id() + " " + what + tries, b.id(), attempts);
        }
    }
}
