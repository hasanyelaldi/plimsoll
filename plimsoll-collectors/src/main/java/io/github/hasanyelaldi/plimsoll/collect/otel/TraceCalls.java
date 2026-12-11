package io.github.hasanyelaldi.plimsoll.collect.otel;

import io.github.hasanyelaldi.plimsoll.collect.otel.OtlpSpans.Span;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.ObservedCall;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import io.github.hasanyelaldi.plimsoll.report.Coverage.TraceFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The calls between services of the graph that traces show (ADR 0020). Traces are compared with the graph, never put
 * into it.
 *
 * <p>A call from A to B is a client span in A with a server span in B under it, A ≠ B. Spans whose
 * {@code service.name} names no service of the graph (Envoy sidecars, for example) are passed through, so the callees
 * are the nearest server spans of graph services under the client span; each of them is one try that reached B. A
 * client span with a client span of the same service as a child (an HTTP client instrumented twice) is left to the
 * inner one, which is the try on the wire. A client span with no callee under it is a call to its
 * {@code server.address} ({@code net.peer.name} before semconv 1.23) when that host's first label names a service of
 * the graph. Failing that, its endpoint ({@code server.address:server.port}) is a call to B when server spans of B,
 * and of no other graph service, were served at that endpoint in the files read: a try that did not reach B (ADR
 * 0021). Otherwise it is a note. A client span to a database or a broker ({@code db.system},
 * {@code messaging.system}) is not a call; the Coverage counts it per kind (#120). Spans of other kinds (producer,
 * consumer, internal) start no call. Each call
 * names the request of its caller and the request the system served, so the core can count per request.
 */
public final class TraceCalls {

    static final String NO_NAME = "(no service.name)";

    /**
     * @param calls  every call, in {@link ObservedCall#ORDER}
     * @param files  per file in the order given, what it held
     * @param notes  client spans that reach no service of the graph, and graph edges no trace shows; sorted
     */
    public record Result(List<ObservedCall> calls, List<TraceFile> files, List<String> notes) {
        public Result {
            calls = List.copyOf(calls);
            files = List.copyOf(files);
            notes = List.copyOf(notes);
        }
    }

    private TraceCalls() {}

    /**
     * Reads {@code files} and extracts the calls between the services of {@code graph}.
     *
     * @param root a file inside it is named relative to it in evidence, one outside it as given
     */
    public static Result read(Path root, List<Path> files, ServiceGraph graph) {
        Path base = root.toAbsolutePath().normalize();
        List<Span> spans = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Path file : files) {
            Path absolute = file.toAbsolutePath().normalize();
            String name = absolute.startsWith(base) && !absolute.equals(base)
                    ? base.relativize(absolute).toString().replace('\\', '/')
                    : file.toString().replace('\\', '/');
            String text;
            try {
                text = Files.readString(absolute, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new InvalidSpecException("--traces " + file + ": cannot read: " + e.getMessage(), e);
            }
            spans.addAll(OtlpSpans.parse(text, name));
            names.add(name);
        }
        return extract(names, spans, graph);
    }

    /** @param files the file names in the order given, as the spans name them */
    public static Result extract(List<String> files, List<Span> spans, ServiceGraph graph) {
        Set<String> services = graph.services().keySet();
        List<Span> ordered = spans.stream()
                .sorted(Comparator.comparing(Span::traceId).thenComparing(Span::spanId)
                        .thenComparing(Span::file).thenComparingInt(Span::line))
                .toList();

        // A span id seen twice in one trace (exported twice) counts once: the first in (file, line) order.
        Map<String, Map<String, Span>> traces = new TreeMap<>();
        for (Span s : ordered) {
            traces.computeIfAbsent(s.traceId(), t -> new LinkedHashMap<>()).putIfAbsent(s.spanId(), s);
        }

        Map<String, Map<String, Span>> endpoints = endpoints(traces, services);
        List<ObservedCall> calls = new ArrayList<>();
        Map<String, List<Span>> unreached = new TreeMap<>();
        Map<String, List<Span>> linked = new TreeMap<>();
        Map<String, List<Span>> ambiguous = new TreeMap<>();
        for (Map<String, Span> trace : traces.values()) {
            Map<String, List<Span>> children = new HashMap<>();
            for (Span s : trace.values()) {
                if (s.parentSpanId() != null) {
                    children.computeIfAbsent(s.parentSpanId(), p -> new ArrayList<>()).add(s);
                }
            }
            for (Span client : trace.values()) {
                if (client.kind() != OtlpSpans.KIND_CLIENT || !services.contains(client.service())
                        || notACall(client) != null) {
                    continue;
                }
                List<Span> direct = children.getOrDefault(client.spanId(), List.of());
                if (direct.stream().anyMatch(c -> c.kind() == OtlpSpans.KIND_CLIENT
                        && client.service().equals(c.service()) && notACall(c) == null)) {
                    continue;
                }
                String[] context = context(client, trace, services);
                List<Span> callees = callees(client, children, services);
                if (!callees.isEmpty()) {
                    for (Span callee : callees) {
                        calls.add(call(client.service(), callee.service(), serverOperation(callee), callee,
                                context));
                    }
                    continue;
                }
                String host = client.attribute("server.address", "net.peer.name");
                String label = host == null ? null : host.split("\\.", 2)[0];
                String method = client.attribute("http.request.method", "http.method");
                String endpoint = endpoint(client, "server.address", "net.peer.name", "server.port", "net.peer.port");
                Map<String, Span> servedBy = endpoint == null ? Map.of() : endpoints.getOrDefault(endpoint, Map.of());
                if (label != null && services.contains(label) && !label.equals(client.service())) {
                    calls.add(call(client.service(), label, method, client, context));
                } else if (servedBy.size() == 1 && !servedBy.containsKey(client.service())) {
                    String callee = servedBy.keySet().iterator().next();
                    calls.add(call(client.service(), callee, method, client, context));
                    linked.computeIfAbsent(client.service() + "\u0000" + endpoint + "\u0000" + callee,
                            k -> new ArrayList<>()).add(client);
                } else if (servedBy.size() > 1) {
                    ambiguous.computeIfAbsent(client.service() + "\u0000" + endpoint, k -> new ArrayList<>())
                            .add(client);
                } else {
                    unreached.computeIfAbsent(client.service() + "\u0000" + (host == null ? "" : host),
                            k -> new ArrayList<>()).add(client);
                }
            }
        }
        calls.sort(ObservedCall.ORDER);

        List<String> notes = new ArrayList<>();
        unreached.forEach((key, list) -> {
            String[] parts = key.split("\u0000", -1);
            Span first = list.get(0);
            String count = list.size() + (list.size() == 1 ? " client span" : " client spans");
            notes.add(parts[1].isEmpty()
                    ? parts[0] + ": " + count + " with no server span of the graph under them and no server.address "
                            + "(first: " + evidence(first) + ")"
                    : parts[0] + ": " + count + " to " + parts[1] + ", which names no service of the graph (first: "
                            + evidence(first) + ")");
        });
        linked.forEach((key, list) -> {
            String[] parts = key.split("\u0000", -1);
            notes.add(parts[0] + ": " + clientSpans(list.size()) + " to " + parts[1] + " counted as calls to "
                    + parts[2] + ", which served that address (first: " + evidence(list.get(0)) + "; served: "
                    + evidence(endpoints.get(parts[1]).get(parts[2])) + ")");
        });
        ambiguous.forEach((key, list) -> {
            String[] parts = key.split("\u0000", -1);
            List<String> served = new ArrayList<>();
            endpoints.get(parts[1]).forEach((service, span) -> served.add(service + " (" + evidence(span) + ")"));
            notes.add(parts[0] + ": " + clientSpans(list.size()) + " to " + parts[1]
                    + ", which several services of the graph served: " + String.join(", ", served) + " (first: "
                    + evidence(list.get(0)) + ")");
        });
        Set<String> observed = new TreeSet<>();
        calls.forEach(c -> observed.add(c.from() + "→" + c.to()));
        Set<String> unobserved = new TreeSet<>();
        for (Edge e : graph.edges()) {
            String pair = e.from() + "→" + e.to();
            if (!observed.contains(pair)) {
                unobserved.add(pair);
            }
        }
        unobserved.forEach(p -> notes.add(p + ": in the graph, no call in traces"));
        notes.sort(Comparator.naturalOrder());

        return new Result(calls, files(files, spans, services), notes);
    }

    /**
     * Per endpoint, the graph services whose server spans were served at it, each with its first span in (trace, span,
     * file, line) order (ADR 0021).
     */
    private static Map<String, Map<String, Span>> endpoints(Map<String, Map<String, Span>> traces,
            Set<String> services) {
        Map<String, Map<String, Span>> out = new HashMap<>();
        for (Map<String, Span> trace : traces.values()) {
            for (Span s : trace.values()) {
                if (s.kind() != OtlpSpans.KIND_SERVER || s.service() == null || !services.contains(s.service())) {
                    continue;
                }
                String endpoint = endpoint(s, "server.address", "net.host.name", "server.port", "net.host.port");
                if (endpoint != null) {
                    out.computeIfAbsent(endpoint, e -> new TreeMap<>()).putIfAbsent(s.service(), s);
                }
            }
        }
        return out;
    }

    /**
     * {@code <address>:<port>}, the port defaulting to that of {@code url.scheme} (80 for http, 443 for https); null
     * without an address or a port.
     */
    private static String endpoint(Span s, String address, String oldAddress, String port, String oldPort) {
        String host = s.attribute(address, oldAddress);
        if (host == null) {
            return null;
        }
        String p = s.attribute(port, oldPort);
        if (p == null) {
            String scheme = s.attribute("url.scheme", "http.scheme");
            p = "http".equals(scheme) ? "80" : "https".equals(scheme) ? "443" : null;
        }
        return p == null ? null : host + ":" + p;
    }

    private static String clientSpans(int n) {
        return n + (n == 1 ? " client span" : " client spans");
    }

    /** The nearest server spans of graph services other than the client's, passing through spans of other names. */
    private static List<Span> callees(Span client, Map<String, List<Span>> children, Set<String> services) {
        List<Span> found = new ArrayList<>();
        Deque<Span> queue = new ArrayDeque<>(children.getOrDefault(client.spanId(), List.of()));
        while (!queue.isEmpty()) {
            Span s = queue.removeFirst();
            if (s.service() == null || !services.contains(s.service())) {
                queue.addAll(children.getOrDefault(s.spanId(), List.of()));
            } else if (s.kind() == OtlpSpans.KIND_SERVER && !s.service().equals(client.service())) {
                found.add(s);
            }
        }
        return found;
    }

    /**
     * The request of the client's service the call was made for (the nearest server span of a graph service above
     * the client span, when it is the client's service) and the request the system served (the outermost server span
     * of a graph service above it). Without one, the topmost span above the client span in the trace stands for it.
     */
    private static String[] context(Span client, Map<String, Span> trace, Set<String> services) {
        String request = null;
        String entry = null;
        boolean nearest = true;
        String top = client.spanId();
        Set<String> seen = new HashSet<>(Set.of(client.spanId()));
        Span s = client;
        while (s.parentSpanId() != null && trace.containsKey(s.parentSpanId()) && seen.add(s.parentSpanId())) {
            s = trace.get(s.parentSpanId());
            top = s.spanId();
            if (s.kind() == OtlpSpans.KIND_SERVER && s.service() != null && services.contains(s.service())) {
                if (nearest && s.service().equals(client.service())) {
                    request = s.spanId();
                }
                nearest = false;
                entry = s.spanId();
            }
        }
        return new String[] {request != null ? request : top, entry != null ? entry : top};
    }

    private static ObservedCall call(String from, String to, String operation, Span span, String[] context) {
        return new ObservedCall(from, to, operation, span.traceId(), span.spanId(), evidence(span), context[0],
                context[1]);
    }

    private static String evidence(Span s) {
        return ObservedCall.evidence(s.file(), s.line(), s.traceId(), s.spanId());
    }

    private static String serverOperation(Span server) {
        String method = server.attribute("http.request.method", "http.method");
        String route = server.attributes().get("http.route");
        if (method == null) {
            return null;
        }
        return route == null ? method : method + " " + route;
    }

    /**
     * {@code database} for a client span with {@code db.system} ({@code db.system.name} from semconv 1.26),
     * {@code messaging} for one with {@code messaging.system}, else {@code null}: such a span talks to a database or a
     * broker, not to another service, whatever its {@code server.address}.
     */
    static String notACall(Span s) {
        if (s.attribute("db.system.name", "db.system") != null) {
            return "database";
        }
        return s.attributes().containsKey("messaging.system") ? "messaging" : null;
    }

    private static List<TraceFile> files(List<String> files, List<Span> spans, Set<String> services) {
        List<TraceFile> out = new ArrayList<>();
        for (String file : files) {
            List<Span> in = spans.stream().filter(s -> s.file().equals(file)).toList();
            Map<String, Integer> unmatched = new TreeMap<>();
            Map<String, Integer> notCalls = new TreeMap<>();
            for (Span s : in) {
                if (s.service() == null || !services.contains(s.service())) {
                    unmatched.merge(s.service() == null ? NO_NAME : s.service(), 1, Integer::sum);
                } else if (s.kind() == OtlpSpans.KIND_CLIENT && notACall(s) != null) {
                    notCalls.merge(notACall(s), 1, Integer::sum);
                }
            }
            out.add(new TraceFile(file, (int) in.stream().map(Span::traceId).distinct().count(), in.size(),
                    counts(unmatched), counts(notCalls)));
        }
        return out;
    }

    private static List<String> counts(Map<String, Integer> byName) {
        return byName.entrySet().stream()
                .map(e -> e.getKey() + " (" + e.getValue() + (e.getValue() == 1 ? " span)" : " spans)"))
                .toList();
    }
}
