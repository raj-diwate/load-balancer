package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Shared helpers for strategy tests. */
final class Fixtures {

    private Fixtures() {
    }

    static Backend backend(String id) {
        return backend(id, 1);
    }

    static Backend backend(String id, int weight) {
        return new Backend(id, URI.create("http://" + id + ".internal:8080"), weight);
    }

    static List<Backend> backends(int n) {
        List<Backend> out = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            out.add(backend("b" + i));
        }
        return out;
    }

    static RequestContext request() {
        return fromIp("10.0.0.1");
    }

    static RequestContext fromIp(String ip) {
        return new RequestContext("r", ip, "http", null, "GET", "/", null, Map.of(), null, 0L);
    }

    /** Pick {@code n} times, count how often each backend id was chosen. */
    static Map<String, Integer> pickCounts(LoadBalancingStrategy s, List<Backend> candidates, int n) {
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < n; i++) {
            counts.merge(s.select(candidates, request()).orElseThrow().id(), 1, Integer::sum);
        }
        return counts;
    }

    /** Simulate {@code n} requests in flight on a backend. */
    static void load(Backend b, int n) {
        for (int i = 0; i < n; i++) {
            b.acquire();
        }
    }
}
