package io.github.raj_diwate.lb.config;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/** Reads config.yaml into a validated {@link LbConfig}, or explains precisely why it can't. */
public final class ConfigLoader {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            // A typo like "helthCheck" must be an error, not silently ignored with defaults.
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            // Two "healthCheck:" sections must be an error; by default the last one silently wins.
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);

    private ConfigLoader() {
    }

    public static LbConfig load(Path file) throws ConfigException {
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException e) {
            throw new ConfigException(file.toString(), List.of("cannot read file: " + e));
        }
        return parse(text, file.toString());
    }

    public static LbConfig parse(String yaml, String source) throws ConfigException {
        if (yaml.isBlank() || yaml.lines().allMatch(l -> l.isBlank() || l.strip().startsWith("#"))) {
            throw new ConfigException(source, List.of("file is empty"));
        }
        LbConfig config;
        try {
            config = YAML.readValue(yaml, LbConfig.class);
        } catch (UnrecognizedPropertyException e) {
            String known = e.getKnownPropertyIds().stream().map(Object::toString).sorted()
                    .collect(Collectors.joining(", "));
            // No line number here on purpose: records are buffered before unknown fields are
            // detected, so Jackson's location points past the object, not at the typo.
            throw new ConfigException(source, List.of("unknown field '" + e.getPropertyName() + "' in "
                    + section(e) + ". Known fields there: " + known));
        } catch (JsonMappingException e) {
            if (e.getCause() instanceof JsonProcessingException parse && !(parse instanceof JsonMappingException)) {
                throw syntaxError(source, parse);
            }
            throw new ConfigException(source, List.of("wrong type or value at " + where(e) + ": " + e.getOriginalMessage()));
        } catch (JsonProcessingException e) {
            throw syntaxError(source, e);
        }
        if (config == null) {
            throw new ConfigException(source, List.of("file is empty"));
        }
        List<String> problems = ConfigValidator.validate(config);
        if (!problems.isEmpty()) {
            throw new ConfigException(source, problems);
        }
        return config;
    }

    private static ConfigException syntaxError(String source, JsonProcessingException e) {
        return new ConfigException(source, List.of("YAML syntax error at " + location(e.getLocation())
                + ": " + e.getOriginalMessage()));
    }

    /** Path of the object holding the unknown field: "top level", "healthCheck", "backends[2]". */
    private static String section(JsonMappingException e) {
        var refs = e.getPath();
        if (refs.size() <= 1) {
            return "top level";
        }
        return refs.subList(0, refs.size() - 1).stream()
                .map(r -> r.getFieldName() != null ? r.getFieldName() : "[" + r.getIndex() + "]")
                .collect(Collectors.joining(".")).replace(".[", "[");
    }

    /** "healthCheck.intervalMs (line 12, column 15)" */
    private static String where(JsonMappingException e) {
        String path = e.getPath().stream()
                .map(r -> r.getFieldName() != null ? r.getFieldName() : "[" + r.getIndex() + "]")
                .collect(Collectors.joining(".")).replace(".[", "[");
        return (path.isEmpty() ? "top level" : path) + " (" + location(e.getLocation()) + ")";
    }

    private static String location(JsonLocation l) {
        return l == null ? "unknown position" : "line " + l.getLineNr() + ", column " + l.getColumnNr();
    }
}
