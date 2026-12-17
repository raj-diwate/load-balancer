package io.github.raj_diwate.lb.testutil;

import io.github.raj_diwate.lb.config.ConfigLoader;
import io.github.raj_diwate.lb.config.LbConfig;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** Builds config.yaml text for tests: free ports, no active checks, no slow start unless overridden. */
public final class TestConfig {

    private final Map<String, String> backends = new LinkedHashMap<>();
    private String extra = "";
    private String server = "server: { port: 0, adminPort: 0 }";
    private String healthCheck = "healthCheck: { enabled: false }";
    private String slowStart = "slowStart: { durationMs: 0 }";

    public static TestConfig create() {
        return new TestConfig();
    }

    public TestConfig backend(String id, URI url, int weight) {
        backends.put(id, "  - { id: " + id + ", url: \"" + url + "\", weight: " + weight + " }");
        return this;
    }

    public TestConfig backend(TestBackend b) {
        return backend(b.name(), b.uri(), 1);
    }

    /** Replaces the server section (keep port 0 / adminPort 0 for tests). */
    public TestConfig server(String yaml) {
        this.server = yaml;
        return this;
    }

    public TestConfig healthCheck(String yaml) {
        this.healthCheck = yaml;
        return this;
    }

    public TestConfig slowStart(String yaml) {
        this.slowStart = yaml;
        return this;
    }

    /** Extra top-level YAML (e.g. "strategy: least-connections"). */
    public TestConfig extra(String yaml) {
        this.extra = yaml;
        return this;
    }

    public String yaml() {
        String s = server + "\n" + healthCheck + "\n" + slowStart + "\n";
        return s + extra + "\nbackends:\n" + backends.values().stream().collect(Collectors.joining("\n")) + "\n";
    }

    public LbConfig parse() throws Exception {
        return ConfigLoader.parse(yaml(), "test");
    }
}
