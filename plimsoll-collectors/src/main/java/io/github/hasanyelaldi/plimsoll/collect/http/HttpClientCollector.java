package io.github.hasanyelaldi.plimsoll.collect.http;

import io.github.hasanyelaldi.plimsoll.collect.kb.DefaultsKb;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint.Hint;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties.Property;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.model.Durations;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.FailureClass;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.RetryConditions;
import io.github.hasanyelaldi.plimsoll.model.RetryPolicy;
import io.github.hasanyelaldi.plimsoll.model.Source;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.util.function.Function;

/**
 * Collects the HTTP client layer of each edge whose {@code edges-hint.yaml} entry names a {@code client}: one
 * {@code http-client} layer, which {@link io.github.hasanyelaldi.plimsoll.collect.GraphAssembler} puts between the
 * caller's Resilience4j decorators and the Istio sidecar.
 *
 * <ul>
 *   <li>{@code webclient-loadbalanced}: Spring Cloud LoadBalancer retries, read from the service's
 *       {@code spring.cloud.loadbalancer.retry.*} properties. They are off unless {@code retry.enabled} is set to
 *       {@code true}; then a failed try is repeated {@code max-retries-on-same-service-instance} times on the same
 *       instance, and that is repeated on {@code max-retries-on-next-service-instance} further instances. The builder
 *       is assumed to be a plain {@code WebClient.builder()}, whose Reactor Netty connector has no response timeout.
 *   <li>{@code restclient}: no retries. Its request factory, and so its timeout, depends on which HTTP library is on
 *       the classpath, which the configuration does not show: the timeout is UNKNOWN.
 * </ul>
 *
 * Each behaviour is checked against the real libraries by {@code LoadBalancerRetryOracleTest} and
 * {@code HttpClientTimeoutOracleTest}.
 *
 * <p>{@link #discover} turns the requests {@link ClientCallScanner} finds in code into edges, for methods no hint
 * names (#37). A request becomes an edge only when its host is a service of the graph and its client goes through
 * Spring Cloud LoadBalancer, so the host is a service id; every other request becomes a note. A
 * {@code @LoadBalanced} WebClient gets the layer above. A {@code @LoadBalanced} RestTemplate or RestClient retries
 * through spring-retry's interceptor, only with spring-retry on the classpath, and for GET only
 * ({@code BlockingLoadBalancerRetryOracleTest}, #130); without a known classpath its attempts are UNKNOWN. Per-client LoadBalancer properties
 * ({@code spring.cloud.loadbalancer.clients.<service>.*}), backoff and custom retryable exceptions are not modelled
 * yet: they give UNKNOWN and a note.
 */
public final class HttpClientCollector {

    public static final String KIND = "http-client";
    static final String LB_KB = "spring-cloud-loadbalancer";
    static final String BLOCKING_KB = "spring-cloud-loadbalancer-blocking";
    static final String WEB_KB = "spring-web";
    private static final String RETRY = "spring.cloud.loadbalancer.retry.";

    /** Where an edge is: the caller, the callee and the operation, as the collected {@link Edge} names them. */
    public record EdgeKey(String from, String to, String operation) {
        static EdgeKey of(Edge e) {
            return new EdgeKey(e.from(), e.to(), e.operation());
        }
    }

    /**
     * @param layers one per hint entry that names a client, in hint order
     * @param notes  configuration that was found but not modelled, in discovery order
     */
    public record Result(Map<EdgeKey, Layer> layers, List<String> notes) {
        public Result {
            layers = Collections.unmodifiableMap(new LinkedHashMap<>(layers));
            notes = List.copyOf(notes);
        }

        public Optional<Layer> layerFor(Edge e) {
            return Optional.ofNullable(layers.get(EdgeKey.of(e)));
        }
    }

    /**
     * Edges found in code, with their HTTP client layers.
     *
     * @param edges one per caller, callee and operation, in source order
     * @param http  the layer of each edge, and the requests that did not become edges
     */
    public record Discovered(List<Edge> edges, Result http) {
        public Discovered {
            edges = List.copyOf(edges);
        }
    }

    private final SpringProperties props;
    private final DefaultsKb kb;
    private final List<String> notes = new ArrayList<>();

    private HttpClientCollector(SpringProperties props, DefaultsKb kb) {
        this.props = props;
        this.kb = kb;
    }

    /** @param serviceRoot the service's module directory, with {@code src/main/resources} */
    public static Result collect(Path serviceRoot, Path edgesHint) {
        return collect(serviceRoot, edgesHint, DefaultsKb.classpath());
    }

    public static Result collect(Path serviceRoot, Path edgesHint, DefaultsKb kb) {
        return collect(SpringProperties.forService(serviceRoot),
                EdgesHint.load(edgesHint, edgesHint.getFileName().toString()), kb);
    }

    public static Result collect(SpringProperties props, EdgesHint hint, DefaultsKb kb) {
        HttpClientCollector c = new HttpClientCollector(props, kb);
        Map<EdgeKey, Layer> layers = new LinkedHashMap<>();
        for (Hint h : hint.methods()) {
            if (h.client() == null) {
                continue;
            }
            EdgeKey key = new EdgeKey(hint.service(), h.to(), h.operation() != null ? h.operation() : h.qualifiedMethod());
            Layer layer = switch (h.client().value()) {
                case "webclient-loadbalanced" -> c.loadBalancedWebClient(h.to(), h.qualifiedMethod(),
                        h.client().evidence());
                case "restclient" -> c.restClient(h.client().evidence());
                default -> throw new IllegalStateException("client " + h.client().value());
            };
            Layer previous = layers.putIfAbsent(key, layer);
            if (previous != null && !previous.equals(layer)) {
                throw new InvalidSpecException(h.evidence() + ": " + key.from() + " -> " + key.to() + " '"
                        + key.operation() + "' is already listed with another client; give each entry its own operation");
            }
        }
        return new Result(layers, c.notes);
    }

    /**
     * @param service  the caller
     * @param calls    the requests in its code
     * @param services the services of the graph
     * @param hint     the caller's edges hint, or null; a request in a method it names is left to the hint
     */
    public static Discovered discover(String service, List<ClientCallScanner.ClientCall> calls, Set<String> services,
            EdgesHint hint, SpringProperties props, DefaultsKb kb) {
        return discover(service, calls, services, hint, props, kb, call -> List.of());
    }

    /**
     * @param outer the layers that wrap a request in code, outermost first, such as a Spring Cloud CircuitBreaker
     *              (#18); asked once for each request that becomes an edge
     */
    public static Discovered discover(String service, List<ClientCallScanner.ClientCall> calls, Set<String> services,
            EdgesHint hint, SpringProperties props, DefaultsKb kb,
            java.util.function.Function<ClientCallScanner.ClientCall, List<Layer>> outer) {
        return discover(service, calls, services, hint, props, kb, outer,
                Val.unknown("whether spring-retry is on the classpath was not read"));
    }

    /**
     * @param springRetry whether spring-retry is on the caller's classpath: the blocking clients retry only with it
     *                    (#130)
     */
    public static Discovered discover(String service, List<ClientCallScanner.ClientCall> calls, Set<String> services,
            EdgesHint hint, SpringProperties props, DefaultsKb kb,
            java.util.function.Function<ClientCallScanner.ClientCall, List<Layer>> outer, Val<Boolean> springRetry) {
        HttpClientCollector c = new HttpClientCollector(props, kb);
        Set<String> hinted = new TreeSet<>();
        Set<EdgeKey> hintEdges = new HashSet<>();
        if (hint != null) {
            for (Hint h : hint.methods()) {
                hinted.add(h.qualifiedMethod());
                hintEdges.add(new EdgeKey(service, h.to(), h.operation() != null ? h.operation() : h.qualifiedMethod()));
            }
        }
        Map<EdgeKey, List<ClientCallScanner.ClientCall>> accepted = new LinkedHashMap<>();
        Map<EdgeKey, Layer> layers = new LinkedHashMap<>();
        for (ClientCallScanner.ClientCall call : calls) {
            if (hinted.contains(call.qualifiedMethod())) {
                continue;
            }
            String request = call.evidence() + ": " + call.qualifiedMethod() + " calls " + call.operation()
                    + " through " + (call.client() == null ? "a client" : call.client());
            if (!call.host().isKnown()) {
                c.notes.add(request + " with a host computed at run time (" + call.uri() + "); not an edge");
                continue;
            }
            String to = call.host().value();
            if (!services.contains(to)) {
                if (Boolean.TRUE.equals(call.loadBalanced().value())) {
                    c.notes.add(request + " on " + to + ", which is not a service of this directory; not an edge");
                }
                continue;
            }
            if (!call.loadBalanced().isKnown() || call.client() == null) {
                c.notes.add(request + " on " + to + "; whether it is load-balanced is not known ("
                        + call.loadBalanced().evidence() + "); not an edge");
                continue;
            }
            if (!call.loadBalanced().value()) {
                c.notes.add(request + " on " + to + " without a load balancer (" + call.loadBalanced().evidence()
                        + "), so the host is resolved by DNS; not an edge");
                continue;
            }
            if (call.handlers().isEmpty() && !call.startup().isEmpty()) {
                List<String> by = new ArrayList<>();
                call.startup().forEach((name, at) -> by.add(name + " at " + at));
                c.notes.add(request + " on " + to + " only from startup callbacks (" + String.join(", ", by)
                        + "), once per start and from no request handler; not an edge (#54)");
                continue;
            }
            if (!call.resilience4j().isEmpty()) {
                c.notes.add(request + " on " + to + " under " + String.join(", ", call.resilience4j())
                        + "; add an edges-hint.yaml entry for " + call.qualifiedMethod()
                        + " so that its Resilience4j layer is read; not an edge");
                continue;
            }
            EdgeKey key = new EdgeKey(service, to, call.operation());
            if (hintEdges.contains(key)) {
                continue;
            }
            if (accepted.containsKey(key)) {
                accepted.get(key).add(call);
                continue;
            }
            accepted.put(key, new ArrayList<>(List.of(call)));
            layers.put(key, call.client().equals("WebClient")
                    ? c.loadBalancedWebClient(to, call.qualifiedMethod(), call.loadBalanced().evidence())
                    : c.loadBalancedBlocking(call, springRetry));
        }
        Map<String, List<Map<String, String>>> split = split(service, calls, hinted, c.notes);
        List<Edge> edges = new ArrayList<>();
        accepted.forEach((key, same) -> {
            ClientCallScanner.ClientCall call = same.get(0);
            Val<Boolean> idempotent = call.method().isKnown()
                    ? HttpMethods.idempotent(call.method().value(), call.host().evidence(), kb)
                    : Val.unknown(call.method().evidence());
            Val<Integer> fanout = Val.unknown("found in code at " + call.evidence()
                    + "; no edges-hint.yaml entry gives its fanout (ADR 0009)");
            edges.add(handlers(service, same, split, new Edge(service, key.to(), call.operation(), idempotent,
                    fanout, outer.apply(call))));
        });
        return new Discovered(edges, new Result(layers, c.notes));
    }

    /** The most alternatives one request handler is split into by branching URIs (#137); beyond it, none. */
    static final int MAX_SPLIT = 16;

    /**
     * #137: the request handlers that reach a request whose URI branches, each with its alternatives: one per
     * combination of the values of the branching requests it reaches, as request {@code file:line} to branch label.
     * A handler that would get more than {@value #MAX_SPLIT} is not split, and the branches it reaches are summed.
     */
    private static Map<String, List<Map<String, String>>> split(String service,
            List<ClientCallScanner.ClientCall> calls, Set<String> hinted, List<String> notes) {
        Map<String, Map<String, Set<String>>> reached = new TreeMap<>();
        Map<String, Set<String>> labels = new TreeMap<>();
        for (ClientCallScanner.ClientCall call : calls) {
            if (call.branch() != null && !hinted.contains(call.qualifiedMethod())) {
                labels.computeIfAbsent(call.evidence(), k -> new TreeSet<>()).add(call.branch());
                for (String h : call.handlers().keySet()) {
                    reached.computeIfAbsent(h, k -> new TreeMap<>())
                            .computeIfAbsent(call.evidence(), k -> new TreeSet<>()).add(call.branch());
                }
            }
        }
        Map<String, List<Map<String, String>>> out = new TreeMap<>();
        reached.forEach((h, requests) -> {
            List<Map<String, String>> combos = new ArrayList<>(List.of(new TreeMap<>()));
            for (Map.Entry<String, Set<String>> r : requests.entrySet()) {
                if (labels.get(r.getKey()).size() < 2) {
                    continue;
                }
                if (combos.size() * r.getValue().size() > MAX_SPLIT) {
                    notes.add(service + ": request handler " + h + " reaches more than " + MAX_SPLIT
                            + " combinations of URIs chosen in branches (" + String.join(", ", requests.keySet())
                            + "); its branches are summed, not alternatives (#137)");
                    return;
                }
                List<Map<String, String>> next = new ArrayList<>();
                for (Map<String, String> combo : combos) {
                    for (String label : r.getValue()) {
                        Map<String, String> more = new TreeMap<>(combo);
                        more.put(r.getKey(), label);
                        next.add(more);
                    }
                }
                combos = next;
            }
            if (combos.size() > 1) {
                out.put(h, combos);
            }
        });
        return out;
    }

    /** {@code Handler#m, requestUrl at File.java:297}: one alternative of a split handler (#137). */
    private static String alternative(String handler, Map<String, String> combo) {
        return handler + ", " + String.join(", ", combo.values());
    }

    /**
     * ADR 0022: an edge every request of which a request handler reaches is an alternative of each such handler in
     * the choice {@code requests of <service>}; an edge with a request no handler reaches is made outside them and
     * stays out of the choice. A handler split by branching URIs (#137) is replaced by those of its alternatives
     * in which one of the edge's requests is made. An edge made only by branches of one request no handler reaches
     * is an alternative of its own in the choice {@code branches at <file:line>}.
     *
     * @param same  the requests that make the edge, the first one first
     * @param split see {@link #split}
     */
    private static Edge handlers(String service, List<ClientCallScanner.ClientCall> same,
            Map<String, List<Map<String, String>>> split, Edge edge) {
        Map<String, String> handlers = new TreeMap<>();
        for (ClientCallScanner.ClientCall call : same) {
            if (call.handlers().isEmpty()) {
                return branches(same, edge);
            }
            handlers.putAll(call.handlers());
        }
        List<String> requests = same.stream().map(ClientCallScanner.ClientCall::evidence).distinct().toList();
        Val<String> choice = Val.explicit("requests of " + service, String.join(", ", requests)
                + ": reached from request handlers of " + service + " (ADR 0022)");
        List<String> where = new ArrayList<>();
        handlers.forEach((name, at) -> where.add(name + " (" + at + ")"));
        Set<String> names = new TreeSet<>();
        List<String> splits = new ArrayList<>();
        for (String h : handlers.keySet()) {
            if (!split.containsKey(h)) {
                names.add(h);
                continue;
            }
            splits.add(h);
            for (Map<String, String> combo : split.get(h)) {
                boolean made = same.stream().anyMatch(call -> call.handlers().containsKey(h)
                        && (call.branch() == null || !combo.containsKey(call.evidence())
                                || combo.get(call.evidence()).equals(call.branch())));
                if (made) {
                    names.add(alternative(h, combo));
                }
            }
        }
        String evidence = String.join(", ", where) + " may reach " + String.join(", ", requests);
        if (!splits.isEmpty()) {
            evidence += "; " + String.join(", ", splits) + " split by the value each URI chosen in branches takes"
                    + " (#137)";
        }
        return new Edge(edge.from(), edge.to(), edge.operation(), edge.idempotent(), edge.fanout(), edge.layers(),
                choice, Val.explicit(names, evidence));
    }

    /** #137: an edge made only by branches of one request no handler reaches is an alternative of its own. */
    private static Edge branches(List<ClientCallScanner.ClientCall> same, Edge edge) {
        String request = same.get(0).evidence();
        if (same.stream().anyMatch(call -> call.branch() == null || !call.evidence().equals(request))) {
            return edge;
        }
        List<String> values = same.stream().map(ClientCallScanner.ClientCall::branch).toList();
        Val<String> choice = Val.explicit("branches at " + request, String.join(", ", values)
                + ": the request at " + request + " takes one of the values its URI is assigned (#137)");
        return new Edge(edge.from(), edge.to(), edge.operation(), edge.idempotent(), edge.fanout(), edge.layers(),
                choice, null);
    }

    // ---- WebClient + Spring Cloud LoadBalancer ---------------------------

    /**
     * @param where  the calling method, e.g. {@code Class#method}
     * @param@param origin where the client is declared or configured
     */
    private Layer loadBalancedWebClient(String to, String where, String origin) {
        String client = "@LoadBalanced WebClient (" + origin + ")";
        Val<Duration> timeout = webClientResponseTimeout(client);
        Set<String> perClient = props.names("spring", "cloud", "loadbalancer", "clients");
        if (perClient.contains(to)) {
            notes.add(to + ": spring.cloud.loadbalancer.clients." + to
                    + ".* found; per-client LoadBalancer properties are not modelled yet, retries of "
                    + where + " are UNKNOWN");
            return new Layer(KIND, unknownRetry("per-client LoadBalancer properties for " + to
                    + " are not modelled", timeout), timeout);
        }

        Val<Boolean> enabled = setting("enabled", HttpClientCollector::bool, Boolean::valueOf);
        if (!enabled.isKnown()) {
            return new Layer(KIND, unknownRetry("LoadBalancer retry switch not known: " + enabled.evidence(), timeout),
                    timeout);
        }
        if (!enabled.value()) {
            String why = client + ": LoadBalancer retry off; " + enabled.evidence();
            return new Layer(KIND, noRetry(new Val<>(1, enabled.source(), why), timeout), timeout,
                    conditions(Val.unknown(why)));
        }

        Val<Integer> same = setting("max-retries-on-same-service-instance", HttpClientCollector::retries,
                Integer::valueOf);
        Val<Integer> next = setting("max-retries-on-next-service-instance", HttpClientCollector::retries,
                Integer::valueOf);
        Val<Integer> attempts;
        if (!same.isKnown() || !next.isKnown()) {
            attempts = Val.unknown("LoadBalancer retries not known: " + same.evidence() + "; " + next.evidence());
        } else {
            Source source = same.source() == Source.EXPLICIT && next.source() == Source.EXPLICIT
                    ? Source.EXPLICIT : Source.LIBRARY_DEFAULT;
            attempts = new Val<>((same.value() + 1) * (next.value() + 1), source, client + ": (same instance "
                    + same.value() + " + 1) x (next instance " + next.value() + " + 1); " + same.evidence() + "; "
                    + next.evidence() + "; " + enabled.evidence());
        }

        Val<Boolean> backoff = setting("backoff.enabled", HttpClientCollector::bool, Boolean::valueOf);
        Val<Duration> initial;
        Val<Double> multiplier;
        Val<Duration> maxBackoff;
        Val<Boolean> jitter;
        if (!backoff.isKnown()) {
            String why = "LoadBalancer backoff switch not known: " + backoff.evidence();
            initial = Val.unknown(why);
            multiplier = Val.unknown(why);
            maxBackoff = Val.unknown(why);
            jitter = Val.unknown(why);
        } else if (backoff.value()) {
            notes.add(backoff.evidence() + ": LoadBalancer backoff is not modelled yet, backoff of "
                    + where + " is UNKNOWN");
            String why = "LoadBalancer backoff is not modelled yet (" + backoff.evidence() + ")";
            initial = Val.unknown(why);
            multiplier = Val.unknown(why);
            maxBackoff = Val.unknown(why);
            jitter = Val.unknown(why);
        } else {
            String why = "no wait between LoadBalancer retries; " + backoff.evidence();
            initial = new Val<>(Duration.ZERO, backoff.source(), why);
            multiplier = new Val<>(1.0, backoff.source(), why);
            maxBackoff = new Val<>(Duration.ZERO, backoff.source(), why);
            jitter = new Val<>(false, backoff.source(), why);
        }
        RetryPolicy retry = new RetryPolicy(attempts, timeout, initial, multiplier, maxBackoff, jitter, retryOn(where));
        return new Layer(KIND, retry, timeout, conditions(retry.retryOn()));
    }

    /**
     * ADR 0014: the failure classes of the LoadBalancer's retryable exceptions and status codes, and what it passes on
     * once it gives up. A status code counts whatever the method: {@code (GET only)} is not narrowed to the edge's
     * method, which keeps the classes an upper bound.
     */
    private RetryConditions conditions(Val<Set<String>> on) {
        return conditions(LB_KB, on);
    }

    private RetryConditions conditions(String library, Val<Set<String>> on) {
        return new RetryConditions(kb.retried(library, on, c -> {
            Matcher m = STATUS.matcher(c);
            return m.matches() ? FailureClass.status(Integer.parseInt(m.group(1))).map(Set::of).orElse(Set.of()) : null;
        }), kb.givesUpAs(library));
    }

    private static final Pattern STATUS = Pattern.compile("status (\\d{3})( \\(GET only\\))?");

    /**
     * A {@code @LoadBalanced} RestTemplate or RestClient (#130): spring-cloud-commons' retrying interceptor, only
     * with spring-retry on the classpath. It retries a GET (any method with {@code retry-on-all-operations}),
     * {@code (same + 1) x (next + 1)} tries, with no wait in between; other methods get one try.
     */
    private Layer loadBalancedBlocking(ClientCallScanner.ClientCall call, Val<Boolean> springRetry) {
        String client = "@LoadBalanced " + call.client() + " (" + call.loadBalanced().evidence() + ")";
        String where = call.qualifiedMethod();
        String to = call.host().value();
        Val<Duration> timeout = blockingTimeout(call, client);
        if (props.names("spring", "cloud", "loadbalancer", "clients").contains(to)) {
            notes.add(to + ": spring.cloud.loadbalancer.clients." + to
                    + ".* found; per-client LoadBalancer properties are not modelled yet, retries of "
                    + where + " are UNKNOWN");
            return new Layer(KIND, unknownRetry("per-client LoadBalancer properties for " + to
                    + " are not modelled", timeout), timeout);
        }
        Val<Boolean> enabled = setting(BLOCKING_KB, "enabled", HttpClientCollector::bool, Boolean::valueOf);
        if (enabled.isKnown() && !enabled.value()) {
            return new Layer(KIND, noRetry(new Val<>(1, enabled.source(), client + ": LoadBalancer retry off; "
                    + enabled.evidence()), timeout), timeout);
        }
        if (!springRetry.isKnown() || !enabled.isKnown()) {
            String why = client + ": the blocking LoadBalancer path retries only with spring-retry on the classpath; "
                    + (springRetry.isKnown() ? "retry switch not known: " + enabled.evidence()
                            : springRetry.evidence());
            notes.add(call.evidence() + ": " + where + " calls " + to + " through a @LoadBalanced " + call.client()
                    + "; " + (springRetry.isKnown() ? "its retry switch is not known"
                            : "whether spring-retry is on its classpath is not known")
                    + ", so its LoadBalancer retries are UNKNOWN");
            return new Layer(KIND, unknownRetry(why, timeout), timeout);
        }
        if (!springRetry.value()) {
            return new Layer(KIND, noRetry(new Val<>(1, springRetry.source(), client + ": no spring-retry, so the "
                    + "LoadBalancer interceptor does not retry; " + springRetry.evidence()), timeout), timeout);
        }
        Val<Boolean> allOperations = setting(BLOCKING_KB, "retry-on-all-operations", HttpClientCollector::bool,
                Boolean::valueOf);
        if (!call.method().isKnown() || !allOperations.isKnown()) {
            return new Layer(KIND, unknownRetry(client + ": the blocking LoadBalancer path retries GET only, unless "
                    + "retry-on-all-operations; " + (call.method().isKnown() ? allOperations.evidence()
                            : "HTTP method not known: " + call.method().evidence()), timeout), timeout);
        }
        String with = springRetry.evidence() + "; " + enabled.evidence();
        if (!"GET".equals(call.method().value()) && !allOperations.value()) {
            String why = client + ": the blocking LoadBalancer path retries GET only; " + call.method().value() + " "
                    + call.method().evidence() + "; " + allOperations.evidence() + "; " + with;
            return new Layer(KIND, noRetry(new Val<>(1, allOperations.source(), why), timeout), timeout,
                    conditions(BLOCKING_KB, Val.unknown(why)));
        }
        Val<Integer> same = setting(BLOCKING_KB, "max-retries-on-same-service-instance", HttpClientCollector::retries,
                Integer::valueOf);
        Val<Integer> next = setting(BLOCKING_KB, "max-retries-on-next-service-instance", HttpClientCollector::retries,
                Integer::valueOf);
        Val<Integer> attempts;
        if (!same.isKnown() || !next.isKnown()) {
            attempts = Val.unknown("LoadBalancer retries not known: " + same.evidence() + "; " + next.evidence());
        } else {
            Source source = same.source() == Source.EXPLICIT && next.source() == Source.EXPLICIT
                    ? Source.EXPLICIT : Source.LIBRARY_DEFAULT;
            attempts = new Val<>((same.value() + 1) * (next.value() + 1), source, client + ": (same instance "
                    + same.value() + " + 1) x (next instance " + next.value() + " + 1); " + same.evidence() + "; "
                    + next.evidence() + "; " + with);
        }
        Val<Duration> none = kb.defaultOr(BLOCKING_KB, RETRY + "backoff", t -> Duration.ZERO,
                "back-off of the blocking LoadBalancer path");
        String why = "no wait between LoadBalancer retries; " + none.evidence();
        Val<Duration> initial = none.isKnown() ? new Val<>(Duration.ZERO, none.source(), why) : Val.unknown(why);
        Val<Double> multiplier = none.isKnown() ? new Val<>(1.0, none.source(), why) : Val.unknown(why);
        Val<Duration> maxBackoff = none.isKnown() ? new Val<>(Duration.ZERO, none.source(), why) : Val.unknown(why);
        Val<Boolean> jitter = none.isKnown() ? new Val<>(false, none.source(), why) : Val.unknown(why);
        Val<Set<String>> retryOn = retryOn(BLOCKING_KB, where);
        // a finite per-try timeout bounds one try, not all of them
        Val<Duration> overall = timeout.isKnown() && !Durations.isUnlimited(timeout.value())
                && !(attempts.isKnown() && attempts.value() == 1)
                ? Val.unknown(client + ": the per-try timeout bounds each try; nothing bounds all of them together "
                        + "that was read")
                : timeout;
        return new Layer(KIND, new RetryPolicy(attempts, timeout, initial, multiplier, maxBackoff, jitter, retryOn),
                overall, conditions(BLOCKING_KB, retryOn));
    }

    /** Exceptions are retried for every method; status codes for GET only, unless retry-on-all-operations. */
    private Val<Set<String>> retryOn(String where) {
        return retryOn(LB_KB, where);
    }

    private Val<Set<String>> retryOn(String library, String where) {
        for (String custom : List.of("retryable-exceptions", "retry-on-all-exceptions")) {
            Optional<Property> p = property(custom);
            if (p.isPresent()) {
                notes.add(p.get().evidence() + ": " + RETRY + custom + " is not modelled yet, retry conditions of "
                        + where + " are UNKNOWN");
                return Val.unknown(RETRY + custom + " is not modelled yet (" + p.get().evidence() + ")");
            }
        }
        Optional<DefaultsKb.Entry> exceptions = kb.lookup(library, RETRY + "retryable-exceptions");
        if (exceptions.isEmpty()) {
            return Val.unknown("retryable-exceptions not set; no verified " + library + " default");
        }
        Set<String> on = new TreeSet<>();
        for (String e : exceptions.get().value().split(",")) {
            on.add(e.strip());
        }
        List<String> evidence = new ArrayList<>(List.of("retryable-exceptions not set; " + exceptions.get().evidence()));
        Source source = Source.LIBRARY_DEFAULT;

        Optional<Property> codes = property("retryable-status-codes");
        if (codes.isPresent()) {
            if (codes.get().isPlaceholder()) {
                return placeholder(codes.get());
            }
            Val<Boolean> all = setting(library, "retry-on-all-operations", HttpClientCollector::bool,
                    Boolean::valueOf);
            if (!all.isKnown()) {
                return Val.unknown("retry-on-all-operations not known: " + all.evidence());
            }
            for (String code : codes.get().values()) {
                on.add("status " + code.strip() + (all.value() ? "" : " (GET only)"));
            }
            evidence.add(codes.get().evidence());
            evidence.add(all.evidence());
            source = Source.EXPLICIT;
        } else {
            Optional<DefaultsKb.Entry> none = kb.lookup(library, RETRY + "retryable-status-codes")
                    .filter(e -> e.value().equals("none"));
            if (none.isEmpty()) {
                return Val.unknown("retryable-status-codes not set; no verified " + library + " default");
            }
            evidence.add("no retryable status codes; " + none.get().evidence());
        }
        return new Val<>(Set.copyOf(on), source, String.join("; ", evidence));
    }

    /**
     * #136: the per-try timeout of a {@code @LoadBalanced} RestTemplate, from how its bean is built.
     * {@code new RestTemplate()} has no timeout (ADR 0011); a {@code RestTemplateBuilder} given a literal connect and
     * read timeout gives up a try that gets no response after both, whichever request factory it picks
     * ({@code RestTemplateTimeoutOracleTest}). Without both, the factory the classpath picks, the
     * {@code spring.http.client} properties and customizers decide: UNKNOWN.
     */
    private Val<Duration> blockingTimeout(ClientCallScanner.ClientCall call, String client) {
        ClientCallScanner.Construction built = call.built();
        if (!"RestTemplate".equals(call.client())) {
            return Val.unknown(client + ": the request factory's timeouts are not read");
        }
        if (built == null) {
            return Val.unknown(client + ": how the RestTemplate is built is not known, so its timeouts are not");
        }
        return switch (built.kind()) {
            case NEW -> kb.defaultOr(WEB_KB, "resttemplate.new.timeout",
                    t -> Durations.parseTimeout(t).orElseThrow(() -> new IllegalStateException("kb timeout " + t)),
                    client + ": " + built.evidence() + " uses HttpURLConnection without connect or read timeout");
            case BUILDER -> built.connect() != null && built.read() != null
                    ? Val.explicit(built.connect().plus(built.read()), client + ": connect timeout "
                            + Durations.format(built.connect()) + " + read timeout " + Durations.format(built.read())
                            + " given to the RestTemplateBuilder at " + built.evidence() + "; a try with no response "
                            + "is given up after both (RestTemplateTimeoutOracleTest)")
                    : Val.unknown(client + ": " + built.evidence() + " sets "
                            + (built.connect() == null && built.read() == null ? "no connect or read timeout"
                                    : built.connect() == null ? "no connect timeout" : "no read timeout")
                            + "; the request factory the classpath picks, spring.http.client properties and "
                            + "customizers decide, not read");
            case OTHER -> Val.unknown(client + ": " + built.evidence() + "; its timeouts are not read");
        };
    }

    /** None (ADR 0011): {@code WebClient.builder()} with Reactor Netty sets no response timeout. */
    private Val<Duration> webClientResponseTimeout(String client) {
        return kb.defaultOr(WEB_KB, "webclient-builder.reactor-netty.response-timeout",
                t -> Durations.parseTimeout(t).orElseThrow(() -> new IllegalStateException("kb timeout " + t)),
                client + ": response timeout of WebClient.builder() with Reactor Netty");
    }

    // ---- RestClient ------------------------------------------------------

    private Layer restClient(String source) {
        String client = "RestClient (" + source + ")";
        String factories = kb.lookup(WEB_KB, "restclient-builder.request-factory")
                .map(e -> "the first of " + e.value() + " on the classpath (" + e.evidence() + ")")
                .orElse("the HTTP library on the classpath");
        String reactor = kb.lookup(WEB_KB, "restclient-builder.reactor-netty.response-timeout")
                .map(e -> "; with reactor-netty " + e.value() + " (" + e.evidence() + ")")
                .orElse("");
        Val<Duration> timeout = Val.unknown(client + ": response timeout depends on the request factory, "
                + factories + reactor + "; classpath not read");
        return new Layer(KIND, noRetry(Val.explicit(1, client + ": RestClient does not retry"), timeout), timeout);
    }

    // ---- values ----------------------------------------------------------

    /** {@code spring.cloud.loadbalancer.retry.<name>}, or its default from the knowledge base. */
    private <T> Val<T> setting(String name, Function<Property, T> parse, Function<String, T> parseKb) {
        return setting(LB_KB, name, parse, parseKb);
    }

    private <T> Val<T> setting(String library, String name, Function<Property, T> parse,
            Function<String, T> parseKb) {
        Optional<Property> p = property(name);
        if (p.isPresent()) {
            return p.get().isPlaceholder()
                    ? placeholder(p.get())
                    : Val.explicit(parse.apply(p.get()), p.get().evidence() + " (" + RETRY + name + ")");
        }
        return kb.defaultOr(library, RETRY + name, parseKb, RETRY + name + " not set");
    }

    private Optional<Property> property(String name) {
        List<String> path = new ArrayList<>(List.of("spring", "cloud", "loadbalancer", "retry"));
        path.addAll(List.of(name.split("\\.")));
        return props.get(path.toArray(String[]::new));
    }

    private static RetryPolicy noRetry(Val<Integer> attempts, Val<Duration> perTry) {
        return new RetryPolicy(attempts, perTry, Val.unknown("no retry"), Val.unknown("no retry"),
                Val.unknown("no retry"), Val.unknown("no retry"), Val.unknown("no retry"));
    }

    private static RetryPolicy unknownRetry(String evidence, Val<Duration> perTry) {
        return new RetryPolicy(Val.unknown(evidence), perTry, Val.unknown(evidence), Val.unknown(evidence),
                Val.unknown(evidence), Val.unknown(evidence), Val.unknown(evidence));
    }

    private static <T> Val<T> placeholder(Property p) {
        return Val.unknown(p.evidence() + ": placeholder " + p.text() + " depends on the environment");
    }

    private static boolean bool(Property p) {
        String t = scalar(p).strip();
        if (t.equalsIgnoreCase("true") || t.equalsIgnoreCase("false")) {
            return Boolean.parseBoolean(t);
        }
        throw invalid(p, "true or false");
    }

    private static int retries(Property p) {
        try {
            int n = Integer.parseInt(scalar(p).strip());
            if (n >= 0) {
                return n;
            }
        } catch (NumberFormatException e) {
            // falls through to the error below
        }
        throw invalid(p, "an integer of at least 0");
    }

    private static String scalar(Property p) {
        if (p.text() == null) {
            throw invalid(p, "a single value");
        }
        return p.text();
    }

    private static InvalidSpecException invalid(Property p, String expected) {
        return new InvalidSpecException(p.evidence() + ": " + String.join(".", p.path()) + " must be " + expected
                + ", got " + (p.text() != null ? p.text() : p.items()));
    }
}
