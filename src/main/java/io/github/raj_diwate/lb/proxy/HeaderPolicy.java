package io.github.raj_diwate.lb.proxy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Decides which headers may cross the proxy, in either direction.
 *
 * <p><b>Hop-by-hop headers</b> (RFC 9110 §7.6.1) describe a single TCP connection, not the
 * message. The client's {@code Connection: keep-alive} is about the client↔LB connection, and
 * means nothing for the LB↔backend connection, so a proxy must remove these headers before
 * forwarding. A sender can also mark <i>any</i> header as hop-by-hop by listing its name in the
 * {@code Connection} header, e.g. {@code Connection: close, X-Debug}; those are removed too.
 *
 * <p>This class is stateless and thread-safe.
 */
public final class HeaderPolicy {

    /** Standard hop-by-hop headers, lower-case. */
    static final Set<String> HOP_BY_HOP = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "proxy-connection",   // non-standard, but still sent by some old clients
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade");

    /**
     * Headers the JDK {@code HttpClient} computes itself and refuses to accept from callers
     * (it throws IllegalArgumentException). {@code Host} becomes the backend's host;
     * the original host is passed on in {@code X-Forwarded-Host}.
     */
    static final Set<String> CLIENT_MANAGED_REQUEST = Set.of(
            "host", "content-length", "expect", "connection", "upgrade");

    /**
     * Response headers that the JDK {@code HttpServer} writes itself. Copying them from the
     * backend would produce duplicates (two Date or two Content-Length headers).
     */
    static final Set<String> SERVER_MANAGED_RESPONSE = Set.of("content-length", "date");

    public static final String X_FORWARDED_FOR = "X-Forwarded-For";
    public static final String X_FORWARDED_PROTO = "X-Forwarded-Proto";
    public static final String X_FORWARDED_HOST = "X-Forwarded-Host";
    public static final String X_REQUEST_ID = "X-Request-Id";

    private HeaderPolicy() {
    }

    /**
     * Builds the header map to send to the backend: drops hop-by-hop and HttpClient-managed
     * headers, then adds the {@code X-Forwarded-*} and {@code X-Request-Id} headers.
     */
    public static Map<String, List<String>> forwardRequestHeaders(Map<String, List<String>> incoming,
                                                                  RequestContext ctx) {
        Set<String> drop = connectionTokens(incoming);
        drop.addAll(HOP_BY_HOP);
        drop.addAll(CLIENT_MANAGED_REQUEST);
        // We set these ourselves below; never trust or duplicate the client's copy.
        drop.add(X_FORWARDED_FOR.toLowerCase(Locale.ROOT));
        drop.add(X_FORWARDED_PROTO.toLowerCase(Locale.ROOT));
        drop.add(X_FORWARDED_HOST.toLowerCase(Locale.ROOT));
        drop.add(X_REQUEST_ID.toLowerCase(Locale.ROOT));

        Map<String, List<String>> out = copyWithout(incoming, drop);

        // X-Forwarded-For is a chain: "client, proxy1, proxy2". Append the address we saw.
        String priorChain = firstValue(incoming, X_FORWARDED_FOR);
        out.put(X_FORWARDED_FOR, List.of(priorChain == null || priorChain.isBlank()
                ? ctx.clientIp()
                : priorChain + ", " + ctx.clientIp()));
        out.put(X_FORWARDED_PROTO, List.of(ctx.scheme()));
        if (ctx.host() != null) {
            out.put(X_FORWARDED_HOST, List.of(ctx.host()));
        }
        out.put(X_REQUEST_ID, List.of(ctx.requestId()));
        return out;
    }

    /** Builds the header map to return to the client: drops hop-by-hop and server-managed headers. */
    public static Map<String, List<String>> forwardResponseHeaders(Map<String, List<String>> fromBackend) {
        Set<String> drop = connectionTokens(fromBackend);
        drop.addAll(HOP_BY_HOP);
        drop.addAll(SERVER_MANAGED_RESPONSE);
        drop.add(":status"); // HTTP/2 pseudo-header, in case the backend speaks h2 later
        return copyWithout(fromBackend, drop);
    }

    /** True if the header must never be forwarded. */
    public static boolean isHopByHop(String name) {
        return HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT));
    }

    /** Header names listed inside the Connection header(s), lower-case. */
    static Set<String> connectionTokens(Map<String, List<String>> headers) {
        Set<String> tokens = new TreeSet<>();
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (!"connection".equalsIgnoreCase(e.getKey())) {
                continue;
            }
            for (String value : e.getValue()) {
                for (String token : value.split(",")) {
                    String t = token.trim().toLowerCase(Locale.ROOT);
                    if (!t.isEmpty()) {
                        tokens.add(t);
                    }
                }
            }
        }
        return tokens;
    }

    /** First value of a header, matched case-insensitively, or null. */
    public static String firstValue(Map<String, List<String>> headers, String name) {
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) {
                return e.getValue().get(0);
            }
        }
        return null;
    }

    private static Map<String, List<String>> copyWithout(Map<String, List<String>> src, Set<String> dropLower) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : src.entrySet()) {
            String name = e.getKey();
            if (name == null || dropLower.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            out.computeIfAbsent(name, k -> new ArrayList<>()).addAll(e.getValue());
        }
        return out;
    }
}
