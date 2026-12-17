package io.github.raj_diwate.lb.proxy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class HeaderPolicyTest {

    private static RequestContext ctx(Map<String, List<String>> headers) {
        return new RequestContext("req-1", "10.0.0.7", "http", "shop.example.com",
                "GET", "/items", "page=2", headers, new byte[0], 0L);
    }

    @Test
    void stripsStandardHopByHopHeaders() {
        Map<String, List<String>> in = new LinkedHashMap<>();
        in.put("Connection", List.of("keep-alive"));
        in.put("Keep-Alive", List.of("timeout=5"));
        in.put("Transfer-Encoding", List.of("chunked"));
        in.put("TE", List.of("trailers"));
        in.put("Trailer", List.of("Expires"));
        in.put("Upgrade", List.of("websocket"));
        in.put("Proxy-Authorization", List.of("Basic abc"));
        in.put("Accept", List.of("application/json"));

        Map<String, List<String>> out = HeaderPolicy.forwardRequestHeaders(in, ctx(in));

        assertThat(out.keySet()).extracting(String::toLowerCase)
                .doesNotContain("connection", "keep-alive", "transfer-encoding", "te", "trailer",
                        "upgrade", "proxy-authorization")
                .contains("accept");
    }

    @Test
    void stripsHeadersNamedInConnectionHeader() {
        Map<String, List<String>> in = new LinkedHashMap<>();
        in.put("Connection", List.of("close, X-Internal-Debug", "X-Other"));
        in.put("X-Internal-Debug", List.of("1"));
        in.put("X-Other", List.of("2"));
        in.put("X-Keep", List.of("3"));

        Map<String, List<String>> out = HeaderPolicy.forwardRequestHeaders(in, ctx(in));

        assertThat(out).doesNotContainKeys("X-Internal-Debug", "X-Other").containsKey("X-Keep");
    }

    @Test
    void dropsHeadersHttpClientManagesItself() {
        Map<String, List<String>> in = new LinkedHashMap<>();
        in.put("Host", List.of("shop.example.com"));
        in.put("Content-Length", List.of("42"));
        in.put("Expect", List.of("100-continue"));

        Map<String, List<String>> out = HeaderPolicy.forwardRequestHeaders(in, ctx(in));

        assertThat(out).doesNotContainKeys("Host", "Content-Length", "Expect");
        assertThat(out.get(HeaderPolicy.X_FORWARDED_HOST)).containsExactly("shop.example.com");
    }

    @Test
    void addsForwardingHeaders() {
        Map<String, List<String>> in = Map.of();
        Map<String, List<String>> out = HeaderPolicy.forwardRequestHeaders(in, ctx(in));

        assertThat(out.get(HeaderPolicy.X_FORWARDED_FOR)).containsExactly("10.0.0.7");
        assertThat(out.get(HeaderPolicy.X_FORWARDED_PROTO)).containsExactly("http");
        assertThat(out.get(HeaderPolicy.X_REQUEST_ID)).containsExactly("req-1");
    }

    @Test
    void appendsToExistingForwardedForChainCaseInsensitively() {
        Map<String, List<String>> in = Map.of("x-forwarded-for", List.of("203.0.113.9, 198.51.100.2"));
        Map<String, List<String>> out = HeaderPolicy.forwardRequestHeaders(in, ctx(in));

        assertThat(out.get(HeaderPolicy.X_FORWARDED_FOR)).containsExactly("203.0.113.9, 198.51.100.2, 10.0.0.7");
        assertThat(out).doesNotContainKey("x-forwarded-for"); // no duplicate in another case
    }

    @Test
    void clientCannotSpoofProtoOrRequestIdHeadersByCase() {
        Map<String, List<String>> in = Map.of("x-forwarded-proto", List.of("https"), "x-request-id", List.of("evil"));
        Map<String, List<String>> out = HeaderPolicy.forwardRequestHeaders(in, ctx(in));

        assertThat(out).doesNotContainKeys("x-forwarded-proto", "x-request-id");
        assertThat(out.get(HeaderPolicy.X_FORWARDED_PROTO)).containsExactly("http");
    }

    @Test
    void responseHeadersDropHopByHopAndServerManaged() {
        Map<String, List<String>> in = new LinkedHashMap<>();
        in.put("connection", List.of("keep-alive"));
        in.put("transfer-encoding", List.of("chunked"));
        in.put("content-length", List.of("10"));
        in.put("date", List.of("Thu, 17 Dec 2026 10:00:00 GMT"));
        in.put("content-type", List.of("text/plain"));
        in.put("set-cookie", List.of("a=1", "b=2"));

        Map<String, List<String>> out = HeaderPolicy.forwardResponseHeaders(in);

        assertThat(out).containsOnlyKeys("content-type", "set-cookie");
        assertThat(out.get("set-cookie")).containsExactly("a=1", "b=2"); // multi-value kept
    }

    @Test
    void isHopByHopIsCaseInsensitive() {
        assertThat(HeaderPolicy.isHopByHop("KEEP-ALIVE")).isTrue();
        assertThat(HeaderPolicy.isHopByHop("Content-Type")).isFalse();
    }
}
