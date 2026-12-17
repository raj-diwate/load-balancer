package io.github.raj_diwate.lb.config;

import io.github.raj_diwate.lb.LbOptions;
import io.github.raj_diwate.lb.sticky.StickySettings;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class ConfigLoaderTest {

    @Test
    void shippedConfigFileIsValid() throws Exception {
        LbConfig c = ConfigLoader.load(Path.of("config.yaml"));
        assertThat(c.backends()).hasSize(3);
        assertThat(c.server().adminToken()).isNull(); // "" means "no token"
        assertThat(c.sticky().secret()).isNull();
    }

    @Test
    void minimalConfigGetsDefaults() throws Exception {
        LbConfig c = ConfigLoader.parse("""
                backends:
                  - id: a
                    url: http://a:80
                """, "test");

        assertThat(c.server().port()).isEqualTo(8080);
        assertThat(c.strategy()).isEqualTo("round-robin");
        assertThat(c.backends().get(0).weight()).isEqualTo(1);
        assertThat(c.healthCheck().intervalMs()).isEqualTo(2000);
        assertThat(c.retry().retryOnStatuses()).containsExactlyInAnyOrder(502, 503, 504);
        assertThat(c.sticky().mode()).isEqualTo("none");
    }

    @Test
    void typoInFieldNameIsAnErrorWithLineAndSuggestions() {
        ConfigException e = catchThrowableOfType(ConfigException.class, () -> ConfigLoader.parse("""
                backends:
                  - { id: a, url: "http://a:80" }
                helthCheck:
                  intervalMs: 1000
                """, "test"));

        assertThat(e.problems()).singleElement().asString()
                .contains("unknown field 'helthCheck' in top level")
                .contains("healthCheck"); // lists the known fields
    }

    @Test
    void typoInNestedSectionNamesTheSection() {
        ConfigException e = catchThrowableOfType(ConfigException.class, () -> ConfigLoader.parse("""
                backends:
                  - { id: a, url: "http://a:80", wieght: 2 }
                """, "test"));

        assertThat(e.problems()).singleElement().asString()
                .contains("unknown field 'wieght' in backends[0]").contains("weight");
    }

    @Test
    void duplicateKeysAreAnErrorNotLastOneWins() {
        assertThatThrownBy(() -> ConfigLoader.parse("""
                backends: [ { id: a, url: "http://a:80" } ]
                healthCheck: { intervalMs: 1000 }
                healthCheck: { intervalMs: 9000 }
                """, "test")).isInstanceOf(ConfigException.class).hasMessageContaining("healthCheck");
    }

    @Test
    void wrongTypeNamesTheFieldPath() {
        ConfigException e = catchThrowableOfType(ConfigException.class, () -> ConfigLoader.parse("""
                backends:
                  - { id: a, url: "http://a:80" }
                healthCheck:
                  intervalMs: fast
                """, "test"));

        assertThat(e.problems()).singleElement().asString().contains("healthCheck.intervalMs").contains("line 4");
    }

    @Test
    void syntaxErrorAndEmptyFile() {
        assertThatThrownBy(() -> ConfigLoader.parse("backends: [ {id: a", "test"))
                .isInstanceOf(ConfigException.class).hasMessageContaining("YAML syntax error");
        assertThatThrownBy(() -> ConfigLoader.parse("", "test"))
                .isInstanceOf(ConfigException.class).hasMessageContaining("empty");
    }

    @Test
    void allValidationProblemsAreReportedAtOnce() {
        ConfigException e = catchThrowableOfType(ConfigException.class, () -> ConfigLoader.parse("""
                strategy: random
                backends:
                  - { id: a, url: "http://a:80" }
                  - { id: a, url: "http://dup:80" }
                  - { id: "bad id!", url: "ftp://x" }
                  - { id: c, url: "http://c:80", weight: 0 }
                healthCheck: { intervalMs: 1000, timeoutMs: 1000 }
                circuitBreaker: { halfOpenMaxCalls: 1, successThreshold: 3 }
                retry: { retryOnStatuses: [404] }
                sticky: { mode: ip }
                """, "test"));

        assertThat(e.problems()).hasSize(9);
        assertThat(String.join("\n", e.problems()))
                .contains("strategy: Unknown strategy 'random'")
                .contains("duplicate id 'a'")
                .contains("id is required and may only contain")
                .contains("url must start with http")
                .contains("weight must be between 1 and 1000, got 0")
                .contains("timeoutMs (1000) must be less than intervalMs (1000)")
                .contains("successThreshold must be <= halfOpenMaxCalls")
                .contains("retryOnStatuses may only contain 5xx")
                .contains("sticky.mode");
    }

    @Test
    void mapsToRuntimeOptions() throws Exception {
        LbConfig c = ConfigLoader.parse("""
                server: { port: 8181, adminPort: 9191, adminToken: s3cret }
                backends: [ { id: a, url: "http://a:80/", weight: 3 } ]
                timeouts: { connectMs: 250, readMs: 2000 }
                retry: { maxRetries: 1, retryOnStatuses: [503] }
                sticky: { mode: cookie, cookieName: SRV, secret: k, maxAgeSeconds: 60 }
                """, "test");

        LbOptions o = ConfigMapper.toOptions(c, null);
        assertThat(o.proxy().port()).isEqualTo(8181);
        assertThat(o.proxy().readTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(o.adminPort()).isEqualTo(9191);
        assertThat(o.adminToken()).isEqualTo("s3cret");
        assertThat(o.retry().maxRetries()).isEqualTo(1);
        assertThat(o.retry().retryOnStatuses()).isEqualTo(Set.of(503));
        assertThat(o.sticky().mode()).isEqualTo(StickySettings.Mode.COOKIE);
        assertThat(o.sticky().maxAge()).isEqualTo(Duration.ofMinutes(1));
        assertThat(ConfigMapper.backends(c).get(0).weight()).isEqualTo(3);
    }

    /** No configured secret → random key, which must survive reloads or every cookie breaks. */
    @Test
    void randomStickySecretIsKeptAcrossReloads() throws Exception {
        LbConfig c = ConfigLoader.parse("backends: [ { id: a, url: \"http://a:80\" } ]\nsticky: { mode: cookie }", "t");
        StickySettings first = ConfigMapper.sticky(c, null);
        StickySettings afterReload = ConfigMapper.sticky(c, first);
        assertThat(afterReload.secret()).isEqualTo(first.secret());
    }
}
