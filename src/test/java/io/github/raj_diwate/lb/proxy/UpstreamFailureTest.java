package io.github.raj_diwate.lb.proxy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class UpstreamFailureTest {

    @Test
    void connectProblemsAre502AndSafeToRetry() {
        assertThat(UpstreamFailure.classify(new ConnectException("refused"))).isEqualTo(UpstreamFailure.CONNECT_FAILED);
        assertThat(UpstreamFailure.classify(new HttpConnectTimeoutException("slow connect")))
                .isEqualTo(UpstreamFailure.CONNECT_FAILED);
        assertThat(UpstreamFailure.CONNECT_FAILED.status()).isEqualTo(502);
        assertThat(UpstreamFailure.CONNECT_FAILED.requestMayHaveBeenSent()).isFalse();
    }

    @Test
    void readTimeoutIs504() {
        assertThat(UpstreamFailure.classify(new HttpTimeoutException("request timed out"))).isEqualTo(UpstreamFailure.TIMEOUT);
        assertThat(UpstreamFailure.TIMEOUT.status()).isEqualTo(504);
    }

    @Test
    void wrappedCauseIsFound() {
        IOException wrapped = new IOException("outer", new ConnectException("inner"));
        assertThat(UpstreamFailure.classify(wrapped)).isEqualTo(UpstreamFailure.CONNECT_FAILED);
    }

    @Test
    void otherIoErrorsAre502AndMayHaveReachedBackend() {
        assertThat(UpstreamFailure.classify(new IOException("connection reset"))).isEqualTo(UpstreamFailure.IO_ERROR);
        assertThat(UpstreamFailure.IO_ERROR.requestMayHaveBeenSent()).isTrue();
    }
}
