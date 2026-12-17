package io.github.raj_diwate.lb.sticky;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Cookie-based sticky sessions: once a client has been served by a backend, send it back to the
 * same backend while that backend is eligible.
 *
 * <p><b>Cookie value:</b> {@code <backendId>.<signature>}, where the signature is an HMAC of the
 * id. Never the internal URL (that would leak network layout), and signed so a client can't
 * write {@code LB_STICKY=b1} by hand and steer itself (or a botnet) onto one chosen server.
 *
 * <p><b>Fallback:</b> if the pinned backend is unhealthy, draining, removed or already failed
 * for this request, the normal strategy picks another and the cookie is re-issued for it. The
 * session state on the old server is then lost, which is the core weakness of stickiness (see
 * README: a shared session store is the better fix).
 *
 * <p>Settings live in a {@code volatile} field so hot reload can change them.
 */
public final class StickySessions {

    private static final String HMAC = "HmacSHA256";

    private volatile StickySettings settings;

    public StickySessions(StickySettings settings) {
        this.settings = Objects.requireNonNull(settings);
    }

    public StickySettings settings() {
        return settings;
    }

    public void update(StickySettings settings) {
        this.settings = Objects.requireNonNull(settings);
    }

    public boolean enabled() {
        return settings.enabled();
    }

    /** Backend id from a valid cookie on this request, if any. */
    public Optional<String> pinnedBackendId(RequestContext ctx) {
        StickySettings s = settings;
        if (!s.enabled()) {
            return Optional.empty();
        }
        return cookieValue(ctx.headers(), s.cookieName()).flatMap(v -> verify(v, s.secret()));
    }

    /**
     * The Set-Cookie header to add to this response, if the client isn't already pinned to the
     * backend that served it.
     */
    public Optional<String> setCookieFor(RequestContext ctx, Backend served) {
        StickySettings s = settings;
        if (!s.enabled() || pinnedBackendId(ctx).filter(served.id()::equals).isPresent()) {
            return Optional.empty();
        }
        StringBuilder c = new StringBuilder()
                .append(s.cookieName()).append('=').append(token(served.id(), s.secret()))
                .append("; Path=/; HttpOnly; SameSite=Lax");
        if (!s.maxAge().isZero()) {
            c.append("; Max-Age=").append(s.maxAge().toSeconds());
        }
        if ("https".equals(ctx.scheme())) {
            c.append("; Secure");
        }
        return Optional.of(c.toString());
    }

    // ---- token format ----

    static String token(String backendId, byte[] secret) {
        return backendId + "." + sign(backendId, secret);
    }

    static Optional<String> verify(String token, byte[] secret) {
        int dot = token.lastIndexOf('.');
        if (dot <= 0 || dot == token.length() - 1) {
            return Optional.empty();
        }
        String id = token.substring(0, dot);
        byte[] expected = sign(id, secret).getBytes(StandardCharsets.US_ASCII);
        byte[] actual = token.substring(dot + 1).getBytes(StandardCharsets.US_ASCII);
        // Constant-time comparison: don't leak how many leading characters matched.
        return MessageDigest.isEqual(expected, actual) ? Optional.of(id) : Optional.empty();
    }

    private static String sign(String id, byte[] secret) {
        try {
            Mac mac = Mac.getInstance(HMAC); // Mac isn't thread-safe; creating one is cheap
            mac.init(new SecretKeySpec(secret, HMAC));
            byte[] full = mac.doFinal(id.getBytes(StandardCharsets.UTF_8));
            // 128 bits is plenty to make guessing infeasible and keeps the cookie short.
            return Base64.getUrlEncoder().withoutPadding().encodeToString(java.util.Arrays.copyOf(full, 16));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    /** Finds a cookie in the Cookie header(s): "a=1; LB_STICKY=b2.xyz; c=3". */
    static Optional<String> cookieValue(Map<String, List<String>> headers, String name) {
        for (Map.Entry<String, List<String>> h : headers.entrySet()) {
            if (!"cookie".equalsIgnoreCase(h.getKey())) {
                continue;
            }
            for (String line : h.getValue()) {
                for (String part : line.split(";")) {
                    int eq = part.indexOf('=');
                    if (eq > 0 && part.substring(0, eq).trim().equals(name)) {
                        String v = part.substring(eq + 1).trim();
                        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                            v = v.substring(1, v.length() - 1);
                        }
                        return v.isEmpty() ? Optional.empty() : Optional.of(v);
                    }
                }
            }
        }
        return Optional.empty();
    }
}
