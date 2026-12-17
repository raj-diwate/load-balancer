package io.github.raj_diwate.lb.strategy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.proxy.RequestContext;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Consistent hashing: the same key (by default the client IP) always goes to the same backend,
 * and adding or removing a backend moves only about 1/n of the keys.
 *
 * <p><b>Why not {@code hash(ip) % n}?</b> With modulo, going from 4 to 5 backends changes the
 * answer for ~80% of clients, so every cache and every session goes cold at once. On a ring,
 * a key belongs to the first backend point clockwise from the key's hash. Removing a backend
 * hands only <i>its</i> keys to the next point; everyone else stays where they were.
 *
 * <p><b>Virtual nodes:</b> with one point per backend, the arcs between points are uneven and
 * one backend can own half the ring. Each backend therefore gets {@code replicas × weight}
 * points spread around the ring, which evens out the shares and makes weights work.
 *
 * <p><b>Thread safety:</b> the ring is an immutable object published through a {@code volatile}
 * field. Lookups are lock-free reads. When the candidate set changes (a backend became unhealthy,
 * was added, changed weight) a new ring is built and swapped in. Two threads may race to build
 * it; both produce the same ring, so the race is harmless.
 *
 * <p>The ring is built from the <i>eligible</i> candidates only. Because consistent hashing only
 * moves the keys of a removed node, rebuilding without an unhealthy backend gives exactly
 * "fail over to the next backend clockwise", and those keys come back when it recovers.
 */
public final class ConsistentHashStrategy implements LoadBalancingStrategy {

    public static final int DEFAULT_REPLICAS = 100;

    private final int replicas;
    private final Function<RequestContext, String> keyExtractor;
    private volatile Ring ring = Ring.EMPTY;

    /** Hashes on the client IP ("IP hash" / IP stickiness). */
    public ConsistentHashStrategy() {
        this(DEFAULT_REPLICAS, RequestContext::clientIp);
    }

    /**
     * @param replicas     virtual nodes per unit of weight
     * @param keyExtractor what to hash: client IP, a user-id header, a path segment...
     */
    public ConsistentHashStrategy(int replicas, Function<RequestContext, String> keyExtractor) {
        if (replicas < 1) {
            throw new IllegalArgumentException("replicas must be >= 1");
        }
        this.replicas = replicas;
        this.keyExtractor = keyExtractor;
    }

    @Override
    public Optional<Backend> select(List<Backend> candidates, RequestContext ctx) {
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        if (candidates.size() == 1) {
            return Optional.of(candidates.get(0));
        }
        String key = keyExtractor.apply(ctx);
        return Optional.of(ringFor(candidates).lookup(hash(key == null ? "" : key)));
    }

    private Ring ringFor(List<Backend> candidates) {
        Ring r = ring;
        if (!r.matches(candidates)) {
            r = Ring.build(candidates, replicas);
            ring = r;
        }
        return r;
    }

    @Override
    public String name() {
        return "consistent-hash";
    }

    /** Affinity beats ramp-up: randomly sending a client elsewhere would break stickiness. */
    @Override
    public boolean supportsSlowStart() {
        return false;
    }

    /**
     * 64-bit hash: FNV-1a over the UTF-8 bytes, then MurmurHash3's finalizer to mix the bits.
     * FNV alone clusters similar strings ("10.0.0.1", "10.0.0.2"); the finalizer spreads them
     * across the whole ring. Deterministic across JVMs, unlike String.hashCode's 32-bit range.
     */
    static long hash(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }

    /**
     * Immutable ring: sorted point hashes and, at the same index, the backend owning each point.
     * Two parallel arrays + binary search are faster and leaner than a TreeMap of boxed Longs.
     */
    static final class Ring {

        static final Ring EMPTY = new Ring(new long[0], new Backend[0], new String[0], new int[0]);

        private final long[] points;
        private final Backend[] owners;
        // What the ring was built from, to detect when it is stale.
        private final String[] ids;
        private final int[] weights;

        private Ring(long[] points, Backend[] owners, String[] ids, int[] weights) {
            this.points = points;
            this.owners = owners;
            this.ids = ids;
            this.weights = weights;
        }

        static Ring build(List<Backend> backends, int replicas) {
            int total = 0;
            for (Backend b : backends) {
                total += replicas * b.effectiveWeight();
            }
            long[] hashes = new long[total];
            Backend[] byIndex = new Backend[total];
            int k = 0;
            for (Backend b : backends) {
                int count = replicas * b.effectiveWeight();
                for (int i = 0; i < count; i++) {
                    hashes[k] = hash(b.id() + "#" + i); // by id, not position: stable when others change
                    byIndex[k] = b;
                    k++;
                }
            }
            // Sort points; keep owners aligned. Ties (astronomically rare) are broken by id.
            Integer[] order = new Integer[total];
            for (int i = 0; i < total; i++) {
                order[i] = i;
            }
            Arrays.sort(order, (x, y) -> {
                int c = Long.compare(hashes[x], hashes[y]);
                return c != 0 ? c : byIndex[x].id().compareTo(byIndex[y].id());
            });
            long[] points = new long[total];
            Backend[] owners = new Backend[total];
            for (int i = 0; i < total; i++) {
                points[i] = hashes[order[i]];
                owners[i] = byIndex[order[i]];
            }
            String[] ids = backends.stream().map(Backend::id).toArray(String[]::new);
            int[] weights = backends.stream().mapToInt(Backend::effectiveWeight).toArray();
            return new Ring(points, owners, ids, weights);
        }

        /** First point at or after {@code h}, wrapping to the start: "clockwise". */
        Backend lookup(long h) {
            int i = Arrays.binarySearch(points, h);
            if (i < 0) {
                i = -i - 1; // insertion point
            }
            return owners[i == points.length ? 0 : i];
        }

        boolean matches(List<Backend> candidates) {
            if (candidates.size() != ids.length) {
                return false;
            }
            for (int i = 0; i < ids.length; i++) {
                Backend b = candidates.get(i);
                if (!b.id().equals(ids[i]) || b.effectiveWeight() != weights[i]) {
                    return false;
                }
            }
            return true;
        }

        int size() {
            return points.length;
        }
    }
}
