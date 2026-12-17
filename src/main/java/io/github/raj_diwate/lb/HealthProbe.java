package io.github.raj_diwate.lb;

import java.net.HttpURLConnection;
import java.net.URI;

/**
 * Container health check: {@code java -cp load-balancer.jar io.github.raj_diwate.lb.HealthProbe [url]}.
 * Exits 0 if the admin /health endpoint answers 200, 1 otherwise.
 *
 * <p>Why a Java class: the runtime image is distroless (no shell, no curl), which keeps the
 * attack surface of an internet-facing component small. The JVM is already there.
 */
public final class HealthProbe {

    private HealthProbe() {
    }

    public static void main(String[] args) {
        System.exit(check(args.length > 0 ? args[0] : "http://127.0.0.1:9090/health") ? 0 : 1);
    }

    static boolean check(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection(java.net.Proxy.NO_PROXY);
            c.setConnectTimeout(2000);
            c.setReadTimeout(2000);
            try {
                return c.getResponseCode() == 200;
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            return false;
        }
    }
}
