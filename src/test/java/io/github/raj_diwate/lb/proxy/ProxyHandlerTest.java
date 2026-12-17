package io.github.raj_diwate.lb.proxy;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ProxyHandlerTest {

    @Test
    void jsonEscapeHandlesQuotesControlCharsAndUnicode() {
        assertThat(ProxyHandler.jsonEscape("say \"hi\"\\ \n\r\t\u0001 é"))
                .isEqualTo("say \\\"hi\\\"\\\\ \\n\\r\\t\\u0001 é");
    }

    @Test
    void readBodyEnforcesLimitWithoutReadingEverything() throws Exception {
        assertThat(ProxyHandler.readBody(new ByteArrayInputStream(new byte[10]), 10)).hasSize(10);
        assertThat(ProxyHandler.readBody(new ByteArrayInputStream(new byte[11]), 10)).isNull();
        assertThat(ProxyHandler.readBody(new ByteArrayInputStream(new byte[0]), 10)).isEmpty();
    }
}
