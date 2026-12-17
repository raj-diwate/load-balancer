package io.github.raj_diwate.lb.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * A backend's response. The body is a stream, not a byte array, so large responses are piped
 * to the client without being held in memory. Closing it releases the pooled connection.
 *
 * @param contentLength declared Content-Length, empty if the backend sent a chunked body
 */
public record ForwardResponse(
        int status,
        Map<String, List<String>> headers,
        InputStream body,
        OptionalLong contentLength) implements AutoCloseable {

    @Override
    public void close() throws IOException {
        body.close();
    }
}
