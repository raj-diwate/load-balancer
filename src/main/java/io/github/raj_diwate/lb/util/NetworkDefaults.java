package io.github.raj_diwate.lb.util;

/**
 * JVM-wide network settings that must be in place before the first HttpServer is created.
 *
 * <p><b>TCP_NODELAY.</b> The JDK's built-in HttpServer leaves Nagle's algorithm on unless
 * {@code sun.net.httpserver.nodelay=true}. It writes response headers and body separately, so
 * the second small write waits for the client's ACK of the first, and Linux delays ACKs by
 * ~40 ms. Measured in stage 8 (300 req/s, fast endpoint): median latency 44.2 ms with Nagle,
 * 1.3 ms without. Production servers (Tomcat, Netty, nginx) enable TCP_NODELAY by default.
 *
 * <p>The JDK reads the property once, when the first HttpServer is created in the JVM, so this
 * must run early: {@code Main} calls it first thing, and {@code ProxyServer} calls it in a static
 * initializer for code that embeds the load balancer. An explicit user setting always wins.
 */
public final class NetworkDefaults {

    public static final String NODELAY = "sun.net.httpserver.nodelay";

    private NetworkDefaults() {
    }

    public static void apply() {
        if (System.getProperty(NODELAY) == null) {
            System.setProperty(NODELAY, "true");
        }
    }
}
