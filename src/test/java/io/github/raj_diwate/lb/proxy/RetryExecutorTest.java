package io.github.raj_diwate.lb.proxy;

import io.github.raj_diwate.lb.backend.Backend;
import io.github.raj_diwate.lb.backend.BackendPool;
import io.github.raj_diwate.lb.health.PassiveHealthTracker;
import io.github.raj_diwate.lb.strategy.RoundRobinStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentMatcher;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Retry rules with a mocked transport: no network, every failure mode on demand. */
@Timeout(30)
class RetryExecutorTest {

    private final BackendTransport transport = mock(BackendTransport.class);
    private final List<String> retries = new ArrayList<>();

    private BackendPool pool(int n) {
        List<Backend> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            list.add(new Backend("b" + i, URI.create("http://b" + i + ":80")));
        }
        return new BackendPool(list);
    }

    private RetryExecutor executor(BackendPool pool, int maxRetries) {
        return new RetryExecutor(new PoolBackendSelector(pool, new RoundRobinStrategy()), transport,
                ProxySettings.defaults(0), new RetryPolicy(maxRetries, true, Set.of(502, 503, 504)),
                new PassiveHealthTracker(true), new ProxyMetrics() {
                    @Override
                    public void onRetry(Backend failed, String reason) {
                        retries.add(failed.id() + ":" + reason);
                    }
                });
    }

    private static RequestContext req(String method) {
        return new RequestContext("r", "1.1.1.1", "http", null, method, "/x", null, Map.of(), null, 0L);
    }

    private static ArgumentMatcher<ForwardRequest> to(String host) {
        return r -> r != null && r.target().getHost().equals(host);
    }

    private static ForwardResponse response(int status) {
        return new ForwardResponse(status, Map.of(), new ByteArrayInputStream(new byte[0]), OptionalLong.of(0));
    }

    private static ForwardResponse trackedResponse(int status, AtomicBoolean closed) {
        InputStream body = new ByteArrayInputStream(new byte[0]) {
            @Override
            public void close() {
                closed.set(true);
            }
        };
        return new ForwardResponse(status, Map.of(), body, OptionalLong.of(0));
    }

    @Test
    void getIsRetriedOnAnotherBackendAfterConnectFailure() throws Exception {
        BackendPool pool = pool(3);
        when(transport.send(argThat(to("b1")))).thenThrow(new ConnectException("refused"));
        when(transport.send(argThat(to("b2")))).thenReturn(response(200));
        when(transport.send(argThat(to("b3")))).thenReturn(response(200));

        ForwardResult result = executor(pool, 2).execute(req("GET"));

        assertThat(result).isInstanceOf(ForwardResult.Success.class);
        ForwardResult.Success s = (ForwardResult.Success) result;
        assertThat(s.backend().id()).isNotEqualTo("b1"); // any other backend
        assertThat(s.attempts()).isEqualTo(2);
        assertThat(retries).containsExactly("b1:connect_failed");
        assertThat(pool.find("b1").orElseThrow().breaker().consecutiveFailures()).isEqualTo(1); // passive saw it
        s.close();
        assertThat(pool.all()).allSatisfy(b -> assertThat(b.activeRequests()).isZero());
    }

    @Test
    void postIsNotRetriedWhenItMayHaveReachedTheBackend() throws Exception {
        BackendPool pool = pool(3);
        when(transport.send(any())).thenThrow(new IOException("connection reset"));

        ForwardResult result = executor(pool, 2).execute(req("POST"));

        assertThat(result).isInstanceOf(ForwardResult.Failure.class);
        assertThat(((ForwardResult.Failure) result).status()).isEqualTo(502);
        verify(transport, times(1)).send(any()); // exactly once: no double charge
        assertThat(retries).isEmpty();
    }

    @Test
    void postIsRetriedWhenConnectionWasRefused() throws Exception {
        BackendPool pool = pool(2);
        when(transport.send(argThat(to("b1")))).thenThrow(new ConnectException("refused"));
        when(transport.send(argThat(to("b2")))).thenReturn(response(201));

        ForwardResult result = executor(pool, 2).execute(req("POST"));

        assertThat(((ForwardResult.Success) result).response().status()).isEqualTo(201);
    }

    @Test
    void timeoutsOnEveryBackendGive504AndEachBackendIsTriedOnce() throws Exception {
        BackendPool pool = pool(3);
        when(transport.send(any())).thenThrow(new HttpTimeoutException("request timed out"));

        ForwardResult result = executor(pool, 5).execute(req("GET"));

        ForwardResult.Failure f = (ForwardResult.Failure) result;
        assertThat(f.status()).isEqualTo(504);
        assertThat(f.attempts()).isEqualTo(3);
        assertThat(f.message()).contains("after 3 attempts");
        for (String host : List.of("b1", "b2", "b3")) {
            verify(transport, times(1)).send(argThat(to(host)));
        }
    }

    @Test
    void stopsAtMaxRetries() throws Exception {
        BackendPool pool = pool(6);
        when(transport.send(any())).thenThrow(new ConnectException("refused"));

        ForwardResult result = executor(pool, 2).execute(req("GET"));

        assertThat(result.attempts()).isEqualTo(3);
        verify(transport, times(3)).send(any());
    }

    @Test
    void retryableStatusIsRetriedAndDiscardedResponseIsClosed() throws Exception {
        BackendPool pool = pool(2);
        AtomicBoolean closed503 = new AtomicBoolean();
        when(transport.send(argThat(to("b1")))).thenReturn(trackedResponse(503, closed503));
        when(transport.send(argThat(to("b2")))).thenReturn(response(200));

        ForwardResult.Success s = (ForwardResult.Success) executor(pool, 2).execute(req("GET"));

        assertThat(s.response().status()).isEqualTo(200);
        assertThat(closed503).isTrue(); // the connection went back to the pool
        assertThat(pool.find("b1").orElseThrow().activeRequests()).isZero();
        s.close();
    }

    @Test
    void retryableStatusWithNoAlternativeReturnsTheRealResponse() throws Exception {
        BackendPool pool = pool(1);
        when(transport.send(any())).thenReturn(response(503));

        ForwardResult result = executor(pool, 2).execute(req("GET"));

        // Not a made-up 502: the client gets what the backend actually said.
        ForwardResult.Success s = (ForwardResult.Success) result;
        assertThat(s.response().status()).isEqualTo(503);
        s.close();
    }

    @Test
    void nonRetryableStatusIsReturnedAsIs() throws Exception {
        BackendPool pool = pool(2);
        when(transport.send(any())).thenReturn(response(500));

        ForwardResult.Success s = (ForwardResult.Success) executor(pool, 2).execute(req("GET"));

        assertThat(s.response().status()).isEqualTo(500);
        verify(transport, times(1)).send(any());
        s.close();
    }

    @Test
    void noEligibleBackendGives503WithoutCallingTransport() throws Exception {
        BackendPool pool = pool(2);
        pool.all().forEach(Backend::startDraining);

        ForwardResult.Failure f = (ForwardResult.Failure) executor(pool, 2).execute(req("GET"));

        assertThat(f.status()).isEqualTo(503);
        assertThat(f.attempts()).isZero();
        verify(transport, never()).send(any());
    }

    @Test
    void unexpectedExceptionStillReleasesTheSlot() throws Exception {
        BackendPool pool = pool(1);
        when(transport.send(any())).thenThrow(new IllegalStateException("bug"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor(pool, 2).execute(req("GET")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(pool.all().get(0).activeRequests()).isZero(); // least-connections isn't poisoned
    }

    @Test
    void zeroRetriesMeansOneAttempt() throws Exception {
        BackendPool pool = pool(3);
        when(transport.send(any())).thenThrow(new ConnectException("refused"));

        ForwardResult.Failure f = (ForwardResult.Failure) executor(pool, 0).execute(req("GET"));

        assertThat(f.status()).isEqualTo(502);
        verify(transport, times(1)).send(any());
    }
}
