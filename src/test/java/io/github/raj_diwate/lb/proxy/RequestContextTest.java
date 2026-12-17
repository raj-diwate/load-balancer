package io.github.raj_diwate.lb.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RequestContextTest {

    private static RequestContext withMethod(String method, String path, String query) {
        return new RequestContext("id", "1.2.3.4", "http", null, method, path, query, Map.of(), null, 0L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "PUT", "DELETE", "OPTIONS"})
    void idempotentMethods(String m) {
        assertThat(withMethod(m, "/", null).isIdempotent()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PATCH", "CONNECT"})
    void nonIdempotentMethods(String m) {
        assertThat(withMethod(m, "/", null).isIdempotent()).isFalse();
    }

    @Test
    void pathAndQueryKeepsEncodingAndHandlesEmptyPath() {
        assertThat(withMethod("GET", "/a%20b", "q=x%26y").pathAndQuery()).isEqualTo("/a%20b?q=x%26y");
        assertThat(withMethod("GET", "", null).pathAndQuery()).isEqualTo("/");
        assertThat(withMethod("GET", "/x", "").pathAndQuery()).isEqualTo("/x");
    }

    @Test
    void reusesSafeClientRequestIdAndReplacesUnsafeOnes() {
        assertThat(RequestContext.resolveRequestId("abc-123_X.y:z")).isEqualTo("abc-123_X.y:z");
        assertThat(RequestContext.resolveRequestId("bad id\nwith newline")).hasSize(36); // UUID
        assertThat(RequestContext.resolveRequestId(null)).hasSize(36);
        assertThat(RequestContext.resolveRequestId("x".repeat(200))).hasSize(36);
    }

    @Test
    void nullBodyBecomesEmpty() {
        assertThat(withMethod("GET", "/", null).body()).isEmpty();
    }
}
