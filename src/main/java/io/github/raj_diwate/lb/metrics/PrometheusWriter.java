package io.github.raj_diwate.lb.metrics;

/**
 * Minimal writer for the Prometheus text exposition format (version 0.0.4):
 * <pre>
 * # HELP lb_requests_total Client requests by response class.
 * # TYPE lb_requests_total counter
 * lb_requests_total{code_class="2xx"} 1027
 * </pre>
 * Each family gets one HELP and one TYPE line before its samples. Label values are escaped
 * (backslash, double quote, newline), since backend ids come from config and could contain
 * anything.
 */
final class PrometheusWriter {

    private final StringBuilder sb = new StringBuilder(8 * 1024);

    PrometheusWriter family(String name, String type, String help) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(' ').append(type).append('\n');
        return this;
    }

    /** @param labels alternating name, value pairs */
    PrometheusWriter sample(String name, double value, String... labels) {
        sb.append(name);
        if (labels.length > 0) {
            sb.append('{');
            for (int i = 0; i < labels.length; i += 2) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(labels[i]).append("=\"").append(escape(labels[i + 1])).append('"');
            }
            sb.append('}');
        }
        sb.append(' ').append(formatValue(value)).append('\n');
        return this;
    }

    static String escape(String v) {
        return v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    static String formatValue(double v) {
        if (Double.isNaN(v)) {
            return "NaN";
        }
        if (Double.isInfinite(v)) {
            return v > 0 ? "+Inf" : "-Inf";
        }
        if (v == Math.rint(v) && Math.abs(v) < 1e15) {
            return Long.toString((long) v); // counters print as integers
        }
        return Double.toString(v); // e.g. 0.0025 or 1.0E-4; both parse as Prometheus floats
    }

    static String le(double bound) {
        return formatValue(bound);
    }

    @Override
    public String toString() {
        return sb.toString();
    }
}
