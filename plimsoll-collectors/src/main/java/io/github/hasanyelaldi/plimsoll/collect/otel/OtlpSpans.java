package io.github.hasanyelaldi.plimsoll.collect.otel;

import com.fasterxml.jackson.core.JsonToken;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.io.YamlTree;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Entry;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.ListNode;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.MapNode;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Node;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Scalar;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Spans read from an OTLP JSON file (ADR 0020): one {@code TracesData} / {@code ExportTraceServiceRequest} object, or
 * several separated by newlines, as the Collector's {@code file} exporter writes them. OTLP 1.x JSON Protobuf
 * Encoding: lowerCamelCase keys, trace and span ids as hex strings, span kinds as integers, and fields with their
 * default value left out (an absent {@code kind} is 0, unspecified). Anything else is invalid input.
 */
public final class OtlpSpans {

    public static final int KIND_INTERNAL = 1;
    public static final int KIND_SERVER = 2;
    public static final int KIND_CLIENT = 3;

    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-fA-F]{32}");
    private static final Pattern SPAN_ID = Pattern.compile("[0-9a-fA-F]{16}");

    /**
     * One span.
     *
     * @param line         the line of the span's object in {@code file}
     * @param traceId      lowercase hex
     * @param spanId       lowercase hex
     * @param parentSpanId lowercase hex, or {@code null} for a root span
     * @param service      the resource's {@code service.name}, or {@code null} without one
     * @param attributes   the span's string, int, bool and double attributes as text
     */
    public record Span(String file, int line, String traceId, String spanId, String parentSpanId, int kind,
            String service, Map<String, String> attributes) {
        public Span {
            attributes = Map.copyOf(attributes);
        }

        public String attribute(String current, String old) {
            String v = attributes.get(current);
            return v != null ? v : attributes.get(old);
        }
    }

    private OtlpSpans() {}

    /** @param file the file as named in evidence and errors */
    public static List<Span> parse(String json, String file) {
        List<Node> batches = YamlTree.parseJsonValues(json, file);
        if (batches.isEmpty()) {
            throw new InvalidSpecException(file + ": no OTLP JSON object");
        }
        List<Span> spans = new ArrayList<>();
        for (Node batch : batches) {
            MapNode root = map(batch, file, "an OTLP JSON object");
            Entry resourceSpans = root.entries().get("resourceSpans");
            if (resourceSpans == null) {
                throw new InvalidSpecException(file + ":" + root.line()
                        + ": not OTLP JSON traces: no resourceSpans (ADR 0020)");
            }
            for (Node rs : list(resourceSpans.value(), file, "resourceSpans").items()) {
                MapNode resourceSpan = map(rs, file, "a resourceSpans item");
                String service = serviceName(resourceSpan, file);
                for (Node ss : items(resourceSpan, "scopeSpans", file)) {
                    for (Node s : items(map(ss, file, "a scopeSpans item"), "spans", file)) {
                        spans.add(span(map(s, file, "a span"), file, service));
                    }
                }
            }
        }
        return spans;
    }

    private static Span span(MapNode s, String file, String service) {
        String traceId = id(s, "traceId", TRACE_ID, file, true);
        String spanId = id(s, "spanId", SPAN_ID, file, true);
        String parent = id(s, "parentSpanId", SPAN_ID, file, false);
        int kind = 0;
        Entry k = s.entries().get("kind");
        if (k != null) {
            if (!(k.value() instanceof Scalar sc) || sc.token() != JsonToken.VALUE_NUMBER_INT) {
                throw new InvalidSpecException(file + ":" + k.keyLine()
                        + ": span kind must be an integer (OTLP JSON), e.g. 2 for server, 3 for client");
            }
            kind = Integer.parseInt(sc.text());
        }
        return new Span(file, s.line(), traceId, spanId, parent, kind, service, attributes(s, file));
    }

    private static String id(MapNode s, String key, Pattern pattern, String file, boolean required) {
        Entry e = s.entries().get(key);
        if (e == null || (!required && e.value() instanceof Scalar sc && sc.text().isEmpty())) {
            if (required) {
                throw new InvalidSpecException(file + ":" + s.line() + ": span without " + key);
            }
            return null;
        }
        if (!(e.value() instanceof Scalar sc) || sc.token() != JsonToken.VALUE_STRING
                || !pattern.matcher(sc.text()).matches()) {
            throw new InvalidSpecException(file + ":" + e.keyLine() + ": " + key
                    + " must be a hex string (OTLP JSON), not base64");
        }
        return sc.text().toLowerCase(Locale.ROOT);
    }

    private static String serviceName(MapNode resourceSpan, String file) {
        Entry resource = resourceSpan.entries().get("resource");
        if (resource == null) {
            return null;
        }
        return attributes(map(resource.value(), file, "a resource"), file).get("service.name");
    }

    private static Map<String, String> attributes(MapNode owner, String file) {
        Map<String, String> out = new TreeMap<>();
        for (Node a : items(owner, "attributes", file)) {
            MapNode attribute = map(a, file, "an attribute");
            Entry key = attribute.entries().get("key");
            Entry value = attribute.entries().get("value");
            if (key == null || !(key.value() instanceof Scalar k) || value == null
                    || !(value.value() instanceof MapNode v)) {
                continue;
            }
            for (String type : List.of("stringValue", "intValue", "boolValue", "doubleValue")) {
                Entry e = v.entries().get(type);
                if (e != null && e.value() instanceof Scalar s) {
                    out.put(k.text(), s.text());
                    break;
                }
            }
        }
        return out;
    }

    private static List<Node> items(MapNode owner, String key, String file) {
        Entry e = owner.entries().get(key);
        return e == null ? List.of() : list(e.value(), file, key).items();
    }

    private static MapNode map(Node n, String file, String what) {
        if (n instanceof MapNode m) {
            return m;
        }
        throw new InvalidSpecException(file + ":" + n.line() + ": expected " + what);
    }

    private static ListNode list(Node n, String file, String key) {
        if (n instanceof ListNode l) {
            return l;
        }
        throw new InvalidSpecException(file + ":" + n.line() + ": " + key + " must be a list");
    }
}
