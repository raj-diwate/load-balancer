package io.github.raj_diwate.lb.sticky;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Locale;

/**
 * Cookie stickiness settings.
 *
 * @param secret HMAC key; random when not configured (stickiness then survives neither a
 *               restart nor a second LB instance, which is documented)
 */
public record StickySettings(Mode mode, String cookieName, byte[] secret, Duration maxAge) {

    public enum Mode { NONE, COOKIE }

    public static StickySettings none() {
        return new StickySettings(Mode.NONE, "LB_STICKY", randomSecret(), Duration.ZERO);
    }

    public static StickySettings cookie(String name, String secretOrNull, Duration maxAge) {
        byte[] key = secretOrNull == null ? randomSecret() : secretOrNull.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return new StickySettings(Mode.COOKIE, name, key, maxAge);
    }

    public static Mode parseMode(String s) {
        return Mode.valueOf(s.trim().toUpperCase(Locale.ROOT));
    }

    public boolean enabled() {
        return mode == Mode.COOKIE;
    }

    private static byte[] randomSecret() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return b;
    }
}
