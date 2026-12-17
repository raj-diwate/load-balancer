package io.github.raj_diwate.lb.backend;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The set of backends, safe to read from thousands of request threads while the admin API or
 * hot reload changes it.
 *
 * <p><b>Copy-on-write:</b> the list is immutable and published through a {@code volatile} field.
 * Readers (every request) just read the reference: no lock, no contention, and they always see a
 * complete, consistent list. Writers (rare: admin calls, config reloads) copy the list, change
 * the copy and swap the reference under a lock, so two writers can't lose each other's change.
 * This is the right trade when reads vastly outnumber writes.
 */
public final class BackendPool {

    private volatile List<Backend> backends;
    private final Object writeLock = new Object();

    public BackendPool(List<Backend> initial) {
        ensureUniqueIds(initial);
        this.backends = List.copyOf(initial);
    }

    /** Every backend, whatever its state. */
    public List<Backend> all() {
        return backends;
    }

    /**
     * Backends that may receive new requests: healthy and circuit not blocking. Strategies only
     * ever see this list, so they never need to know about health.
     *
     * <p>Hot path (every request): when everything is eligible, the shared immutable snapshot is
     * returned as is, with no allocation.
     */
    public List<Backend> eligible() {
        List<Backend> snapshot = backends;
        int i = 0;
        while (i < snapshot.size() && snapshot.get(i).isEligible()) {
            i++;
        }
        if (i == snapshot.size()) {
            return snapshot;
        }
        List<Backend> out = new ArrayList<>(snapshot.size());
        out.addAll(snapshot.subList(0, i));
        for (int j = i + 1; j < snapshot.size(); j++) {
            if (snapshot.get(j).isEligible()) {
                out.add(snapshot.get(j));
            }
        }
        return out;
    }

    public Optional<Backend> find(String id) {
        for (Backend b : backends) {
            if (b.id().equals(id)) {
                return Optional.of(b);
            }
        }
        return Optional.empty();
    }

    public void add(Backend backend) {
        synchronized (writeLock) {
            if (find(backend.id()).isPresent()) {
                throw new IllegalArgumentException("Duplicate backend id: " + backend.id());
            }
            List<Backend> copy = new ArrayList<>(backends);
            copy.add(backend);
            backends = List.copyOf(copy);
        }
    }

    /** @return the removed backend, if it was present. */
    public Optional<Backend> remove(String id) {
        synchronized (writeLock) {
            Optional<Backend> found = find(id);
            found.ifPresent(b -> {
                List<Backend> copy = new ArrayList<>(backends);
                copy.remove(b);
                backends = List.copyOf(copy);
            });
            return found;
        }
    }

    /** Removes exactly this instance (not merely a backend with the same id). */
    public boolean removeExact(Backend backend) {
        synchronized (writeLock) {
            if (backends.stream().noneMatch(b -> b == backend)) {
                return false;
            }
            List<Backend> copy = new ArrayList<>(backends);
            copy.removeIf(b -> b == backend);
            backends = List.copyOf(copy);
            return true;
        }
    }

    /** Swaps one backend for another in the same position, atomically for readers. */
    public void replace(Backend old, Backend replacement) {
        synchronized (writeLock) {
            List<Backend> copy = new ArrayList<>(backends);
            int i = -1;
            for (int j = 0; j < copy.size(); j++) {
                if (copy.get(j) == old) {
                    i = j;
                }
            }
            if (i < 0) {
                throw new IllegalArgumentException("Not in pool: " + old);
            }
            copy.set(i, replacement);
            backends = List.copyOf(copy);
        }
    }

    public int size() {
        return backends.size();
    }

    private static void ensureUniqueIds(List<Backend> list) {
        long distinct = list.stream().map(Backend::id).distinct().count();
        if (distinct != list.size()) {
            throw new IllegalArgumentException("Backend ids must be unique: " + list);
        }
    }
}
