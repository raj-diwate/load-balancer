package io.github.raj_diwate.lb.proxy;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * A request ready to go to a specific backend: target URL resolved, headers already filtered.
 *
 * @param readTimeout how long to wait for the backend's response headers
 */
public record ForwardRequest(
        URI target,
        String method,
        Map<String, List<String>> headers,
        byte[] body,
        Duration readTimeout) {
}
