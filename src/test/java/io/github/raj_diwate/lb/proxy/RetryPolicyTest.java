package io.github.raj_diwate.lb.proxy;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RetryPolicyTest {

    private static RequestContext req(String method) {
        return new RequestContext("r", "1.1.1.1", "http", null, method, "/", null, Map.of(), null, 0L);
    }

    private final RetryPolicy policy = new RetryPolicy(2, true, Set.of(502, 503, 504));

    @Test
    void idempotentRequestsRetryOnAnyTransportFailure() {
        for (UpstreamFailure f : UpstreamFailure.values()) {
            assertThat(policy.mayRetry(req("GET"), f)).isTrue();
            assertThat(policy.mayRetry(req("PUT"), f)).isTrue();
        }
    }

    @Test
    void postRetriesOnlyWhenRequestNeverLeft() {
        assertThat(policy.mayRetry(req("POST"), UpstreamFailure.CONNECT_FAILED)).isTrue();
        assertThat(policy.mayRetry(req("POST"), UpstreamFailure.TIMEOUT)).isFalse();  // may have been processed
        assertThat(policy.mayRetry(req("POST"), UpstreamFailure.IO_ERROR)).isFalse(); // may have been processed
        assertThat(policy.mayRetry(req("PATCH"), UpstreamFailure.IO_ERROR)).isFalse();
    }

    @Test
    void postConnectFailureRetryCanBeDisabled() {
        RetryPolicy strict = new RetryPolicy(2, false, Set.of());
        assertThat(strict.mayRetry(req("POST"), UpstreamFailure.CONNECT_FAILED)).isFalse();
        assertThat(strict.mayRetry(req("GET"), UpstreamFailure.CONNECT_FAILED)).isTrue();
    }

    @Test
    void statusRetriesOnlyForIdempotentAndListedStatuses() {
        assertThat(policy.mayRetry(req("GET"), 503)).isTrue();
        assertThat(policy.mayRetry(req("GET"), 500)).isFalse(); // app error: another server would say the same
        assertThat(policy.mayRetry(req("POST"), 503)).isFalse();
    }
}
