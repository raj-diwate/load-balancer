package io.github.raj_diwate.lb.proxy;

import java.io.IOException;

/**
 * Sends one request to one backend. This is the seam between "what the load balancer decides"
 * and "how bytes move": today it is implemented with the JDK {@code HttpClient}; a Netty
 * implementation could replace it without touching strategies, health checks or retries.
 *
 * <p>Implementations must be thread-safe: one instance serves every request.
 */
public interface BackendTransport extends AutoCloseable {

    /**
     * Sends the request and returns once the response status and headers have arrived.
     * The caller must close the returned response so the connection goes back to the pool.
     *
     * @throws IOException          on connect failure, timeout, reset or malformed response
     * @throws InterruptedException if the calling thread is interrupted
     */
    ForwardResponse send(ForwardRequest request) throws IOException, InterruptedException;

    @Override
    default void close() {
    }
}
