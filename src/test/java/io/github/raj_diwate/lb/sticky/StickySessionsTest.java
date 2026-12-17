package io.github.raj_diwate.lb.sticky;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StickySessionsTest {

    private static final byte[] KEY = "test-key".getBytes(StandardCharsets.UTF_8);
    private final StickySessions sticky = new StickySessions(StickySettings.cookie("LB_STICKY", "test-key", Duration.ZERO));
    private final Backend b1 = new Backend("b1", URI.create("http://b1:1"));
    private final Backend b2 = new Backend("b2", URI.create("http://b2:1"));

    private static RequestContext withCookie(String cookieHeader) {
        Map<String, List<String>> h = cookieHeader == null ? Map.of() : Map.of("Cookie", List.of(cookieHeader));
        return new RequestContext("r", "1.1.1.1", "http", null, "GET", "/", null, h, null, 0L);
    }

    @Test
    void signedTokenRoundTrips() {
        String t = StickySessions.token("b1", KEY);
        assertThat(t).startsWith("b1.").doesNotContain("http");
        assertThat(StickySessions.verify(t, KEY)).hasValue("b1");
    }

    @Test
    void forgedOrTamperedTokensAreRejected() {
        String t = StickySessions.token("b1", KEY);
        assertThat(StickySessions.verify("b1", KEY)).isEmpty();                      // no signature
        assertThat(StickySessions.verify("b2" + t.substring(2), KEY)).isEmpty();     // id swapped
        assertThat(StickySessions.verify(t, "other".getBytes())).isEmpty();          // another LB's key
        assertThat(StickySessions.verify(".", KEY)).isEmpty();
    }

    @Test
    void idsWithDotsStillWork() {
        String t = StickySessions.token("web.eu-1", KEY);
        assertThat(StickySessions.verify(t, KEY)).hasValue("web.eu-1");
    }

    @Test
    void findsCookieAmongOthers() {
        String t = StickySessions.token("b2", KEY);
        assertThat(sticky.pinnedBackendId(withCookie("theme=dark; LB_STICKY=" + t + "; lang=en"))).hasValue("b2");
        assertThat(sticky.pinnedBackendId(withCookie("LB_STICKY=\"" + t + "\""))).hasValue("b2"); // quoted
        assertThat(sticky.pinnedBackendId(withCookie("X_LB_STICKY=" + t))).isEmpty();          // different name
        assertThat(sticky.pinnedBackendId(withCookie(null))).isEmpty();
    }

    @Test
    void setsCookieOnlyWhenNotAlreadyPinnedToThatBackend() {
        assertThat(sticky.setCookieFor(withCookie(null), b1)).hasValueSatisfying(c -> assertThat(c)
                .startsWith("LB_STICKY=b1.").contains("Path=/").contains("HttpOnly").contains("SameSite=Lax")
                .doesNotContain("Max-Age").doesNotContain("Secure"));

        String pinnedToB1 = "LB_STICKY=" + StickySessions.token("b1", KEY);
        assertThat(sticky.setCookieFor(withCookie(pinnedToB1), b1)).isEmpty();   // already right
        assertThat(sticky.setCookieFor(withCookie(pinnedToB1), b2)).isPresent(); // fell back: re-pin
    }

    @Test
    void maxAgeAndDisabledMode() {
        sticky.update(StickySettings.cookie("S", "k", Duration.ofHours(1)));
        assertThat(sticky.setCookieFor(withCookie(null), b1)).hasValueSatisfying(c -> assertThat(c).contains("Max-Age=3600"));

        sticky.update(StickySettings.none());
        assertThat(sticky.setCookieFor(withCookie(null), b1)).isEmpty();
        assertThat(sticky.pinnedBackendId(withCookie("LB_STICKY=" + StickySessions.token("b1", KEY)))).isEmpty();
    }
}
