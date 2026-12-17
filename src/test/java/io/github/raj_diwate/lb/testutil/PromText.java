package io.github.raj_diwate.lb.testutil;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

/** Parses Prometheus text format samples into "name{labels}" → value, for assertions. */
public final class PromText {

    private PromText() {
    }

    public static Map<String, Double> samples(String text) {
        return Arrays.stream(text.split("\n"))
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .collect(Collectors.toMap(l -> l.substring(0, l.lastIndexOf(' ')),
                        l -> Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1).replace("+Inf", "Infinity"))));
    }
}
