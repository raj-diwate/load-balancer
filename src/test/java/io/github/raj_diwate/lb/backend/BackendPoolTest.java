package io.github.raj_diwate.lb.backend;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackendPoolTest {

    private static Backend b(String id) {
        return new Backend(id, URI.create("http://" + id + ":80"));
    }

    @Test
    void addFindRemove() {
        BackendPool pool = new BackendPool(List.of(b("a")));
        pool.add(b("b"));

        assertThat(pool.find("b")).isPresent();
        assertThat(pool.remove("a")).isPresent();
        assertThat(pool.remove("a")).isEmpty();
        assertThat(pool.all()).extracting(Backend::id).containsExactly("b");
    }

    @Test
    void rejectsDuplicateIds() {
        assertThatThrownBy(() -> new BackendPool(List.of(b("a"), b("a")))).isInstanceOf(IllegalArgumentException.class);
        BackendPool pool = new BackendPool(List.of(b("a")));
        assertThatThrownBy(() -> pool.add(b("a"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void snapshotsAreImmutableAndUnaffectedByLaterWrites() {
        BackendPool pool = new BackendPool(List.of(b("a")));
        List<Backend> snapshot = pool.all();

        pool.add(b("b"));

        assertThat(snapshot).hasSize(1); // readers holding the old list are not disturbed
        assertThatThrownBy(() -> snapshot.add(b("x"))).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void concurrentWritersNeverLoseUpdatesAndReadersNeverFail() throws Exception {
        BackendPool pool = new BackendPool(List.of());
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> readerError = new AtomicReference<>();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int r = 0; r < 4; r++) {
                exec.submit(() -> {
                    while (!stop.get()) {
                        try {
                            for (Backend x : pool.all()) {
                                x.id();
                            }
                        } catch (Throwable t) {
                            readerError.set(t);
                        }
                    }
                });
            }
            try (var writers = Executors.newFixedThreadPool(8)) {
                for (int i = 0; i < 500; i++) {
                    int n = i;
                    writers.submit(() -> pool.add(b("b" + n)));
                }
            }
            stop.set(true);
        }

        assertThat(pool.size()).isEqualTo(500);
        assertThat(readerError.get()).isNull();
    }

    @Test
    void activeRequestCountingAndWeightValidation() {
        Backend x = b("x");
        x.acquire();
        x.acquire();
        x.release();
        assertThat(x.activeRequests()).isEqualTo(1);

        assertThatThrownBy(() -> x.setWeight(0)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Backend("y", URI.create("http://y:1/")).resolve("/a?b=1").toString())
                .isEqualTo("http://y:1/a?b=1");
    }
}
