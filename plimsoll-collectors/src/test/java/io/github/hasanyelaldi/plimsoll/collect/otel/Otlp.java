package io.github.hasanyelaldi.plimsoll.collect.otel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Test helper: OTLP JSON batches written by hand, one resource per service. */
final class Otlp {

    static final String TRACE = "0af7651916cd43dd8448eb211c80319c";

    private final Map<String, List<String>> spans = new TreeMap<>();

    /** A span of {@code service} in {@link #TRACE}; ids are numbers, parent 0 is none; attributes are key, value. */
    Otlp span(String service, int id, int parent, int kind, String... attributes) {
        return span(service, TRACE, id, parent, kind, attributes);
    }

    Otlp span(String service, String trace, int id, int parent, int kind, String... attributes) {
        List<String> attrs = new ArrayList<>();
        for (int i = 0; i < attributes.length; i += 2) {
            attrs.add("{\"key\":\"" + attributes[i] + "\",\"value\":{\"stringValue\":\"" + attributes[i + 1] + "\"}}");
        }
        spans.computeIfAbsent(service, s -> new ArrayList<>()).add("{\"traceId\":\"" + trace + "\",\"spanId\":\""
                + id(id) + "\"" + (parent == 0 ? "" : ",\"parentSpanId\":\"" + id(parent) + "\"")
                + ",\"name\":\"s" + id + "\",\"kind\":" + kind
                + (attrs.isEmpty() ? "" : ",\"attributes\":[" + String.join(",", attrs) + "]") + "}");
        return this;
    }

    static String id(int id) {
        return "%016x".formatted(id);
    }

    /** One batch on one line. */
    String json() {
        List<String> resources = new ArrayList<>();
        spans.forEach((service, list) -> resources.add("{\"resource\":{\"attributes\":[{\"key\":\"service.name\","
                + "\"value\":{\"stringValue\":\"" + service + "\"}}]},\"scopeSpans\":[{\"scope\":{\"name\":\"t\"},"
                + "\"spans\":[" + String.join(",", list) + "]}]}"));
        return "{\"resourceSpans\":[" + String.join(",", resources) + "]}";
    }
}
