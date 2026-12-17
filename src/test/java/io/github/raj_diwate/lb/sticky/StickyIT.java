package io.github.raj_diwate.lb.sticky;

import io.github.raj_diwate.lb.LoadBalancer;
import io.github.raj_diwate.lb.testutil.TestBackend;
import io.github.raj_diwate.lb.testutil.TestConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Cookie stickiness through the real proxy (round robin would otherwise alternate). */
@Timeout(30)
class StickyIT {

    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final List<TestBackend> backends = new ArrayList<>();
    private LoadBalancer lb;

    @BeforeEach
    void setUp() throws Exception {
        TestConfig cfg = TestConfig.create().extra("sticky: { mode: cookie, secret: test }");
        for (int i = 1; i <= 3; i++) {
            TestBackend b = TestBackend.start("b" + i);
            backends.add(b);
            cfg.backend(b);
        }
        lb = LoadBalancer.fromConfig(cfg.parse()).start();
    }

    @AfterEach
    void tearDown() {
        lb.close();
        backends.forEach(TestBackend::stop);
        client.close();
    }

    private HttpResponse<String> get(String cookie) throws Exception {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + lb.port() + "/"));
        if (cookie != null) {
            r.header("Cookie", cookie);
        }
        return client.send(r.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Optional<String> stickyCookie(HttpResponse<?> r) {
        return r.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith("LB_STICKY="))
                .map(c -> c.substring(0, c.indexOf(';'))).findFirst();
    }

    @Test
    void clientWithCookieStaysOnOneBackend() throws Exception {
        HttpResponse<String> first = get(null);
        String cookie = stickyCookie(first).orElseThrow();
        String home = first.headers().firstValue("X-Backend").orElseThrow();

        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 12; i++) {
            HttpResponse<String> r = get(cookie);
            seen.add(r.headers().firstValue("X-Backend").orElseThrow());
            assertThat(stickyCookie(r)).isEmpty(); // already pinned correctly: no new cookie
        }
        assertThat(seen).containsExactly(home);
    }

    @Test
    void fallsBackAndRepinsWhenPinnedBackendIsUnavailable() throws Exception {
        HttpResponse<String> first = get(null);
        String cookie = stickyCookie(first).orElseThrow();
        String home = first.headers().firstValue("X-Backend").orElseThrow();

        lb.drain(home);
        HttpResponse<String> moved = get(cookie);

        String newHome = moved.headers().firstValue("X-Backend").orElseThrow();
        assertThat(moved.statusCode()).isEqualTo(200);
        assertThat(newHome).isNotEqualTo(home);
        String newCookie = stickyCookie(moved).orElseThrow();
        assertThat(newCookie).startsWith("LB_STICKY=" + newHome + ".");
        assertThat(get(newCookie).headers().firstValue("X-Backend")).hasValue(newHome);
    }

    @Test
    void forgedCookieIsIgnored() throws Exception {
        HttpResponse<String> r = get("LB_STICKY=b3.forged");
        // Treated as no cookie: normal selection, and a valid cookie is issued.
        assertThat(stickyCookie(r)).isPresent();
        assertThat(stickyCookie(r).orElseThrow()).doesNotEndWith("forged");
    }

    @Test
    void backendCookiesArePreservedAlongsideTheStickyCookie() throws Exception {
        backends.forEach(b -> b.respondWith((ex, req) -> {
            ex.getResponseHeaders().add("Set-Cookie", "session=abc; Path=/");
            TestBackend.text(ex, 200, "ok");
        }));
        HttpResponse<String> r = get(null);
        assertThat(r.headers().allValues("Set-Cookie")).hasSize(2)
                .anySatisfy(c -> assertThat(c).startsWith("session=abc"))
                .anySatisfy(c -> assertThat(c).startsWith("LB_STICKY="));
    }
}
