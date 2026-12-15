package io.github.hasanyelaldi.plimsoll.collect.gateway;

import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.CustomizerScanner;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.CustomizerScanner.Customizations;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.CustomizerScanner.Factory;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.SpringCloudCircuitBreakers;
import io.github.hasanyelaldi.plimsoll.collect.http.HttpMethods;
import io.github.hasanyelaldi.plimsoll.collect.kb.DefaultsKb;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint.OperationHint;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.Resilience4jConfig.BreakerConfig;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringDurations;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties.Property;
import io.github.hasanyelaldi.plimsoll.collect.spring.RequestMappingScanner.Mapping;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.model.CircuitBreaker;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Collects the routes of a Spring Cloud Gateway (WebFlux) service: each route to {@code lb://<service>} becomes an
 * edge gateway → service, its {@code Path} predicate the operation, and its Retry filters (the gateway's
 * {@code default-filters} first, then the route's own) {@code spring-cloud-gateway} layers.
 *
 * <p>Filters are read from {@code spring.cloud.gateway.server.webflux.*}, or from the legacy
 * {@code spring.cloud.gateway.*} prefix when the new one is absent, in the expanded ({@code name} / {@code args})
 * and the shortcut ({@code Retry=3,INTERNAL_SERVER_ERROR,GET}) forms.
 *
 * <p>Retry counts retries only: {@code totalAttempts = retries + 1}. Its {@code methods}, {@code statuses},
 * {@code series} and {@code exceptions} go into {@code retryOn} as {@code method POST}, {@code status ...},
 * {@code series ...} and exception class names. The per-try timeout is the gateway HTTP client's response timeout,
 * global or per route, unlimited when neither is set (ADR 0011); a try that hits it fails with the gateway's
 * {@code TimeoutException}, which Retry repeats by default. The Retry {@code timeout} bounds the whole retry
 * sequence, so it is the layer's overall timeout.
 *
 * <p>When the callee's request mappings are given, the route's operations are the mappings its {@code Path}
 * predicates reach after {@code StripPrefix} (and its {@code Method} predicate, if any, allows). A Retry filter then
 * applies only if one of them uses a method in its {@code methods}: otherwise it is a layer with one try. The edge is
 * idempotent if every operation that a Retry filter repeats is (every operation, if none is repeated), per RFC 9110
 * ({@link HttpMethods}). A request takes one route and one operation, so the route stays one edge, carrying the worst
 * operation. Paths that other filters rewrite ({@code RewritePath}, {@code PrefixPath}, {@code SetPath}) or patterns
 * other than literal segments with an optional trailing {@code /**} leave the operations, and so idempotency,
 * UNKNOWN. An {@code operations} entry of the gateway's {@code edges-hint.yaml} overrides an operation's idempotency.
 *
 * <p>The routes of one gateway are alternatives: a request takes the first route whose predicates match, so every
 * edge carries the choice {@code requests of <gateway>} (ADR 0012, checked by {@code GatewayRetryOracleTest}). Each
 * route is an alternative of its own; the gateway's own request handlers are further alternatives of the same choice,
 * set on its code edges by {@code HttpClientCollector} (ADR 0022, #58).
 *
 * <p>The first CircuitBreaker filter of a route is the breaker of its outermost gateway layer (ADR 0015); a further
 * one is noted. Filters run in the order they are listed, default-filters first, so a CircuitBreaker listed before
 * Retry wraps all tries and one listed after it wraps each try. Either way a TimeLimiter timeout ends the request
 * after that try: the breaker turns it into a 504, which Retry does not repeat. Both are checked against the real
 * gateway by {@code GatewayRetryOracleTest}.
 *
 * <p>The breaker's settings and its TimeLimiter come from Spring Cloud CircuitBreaker (#18): the gateway's
 * {@code Customizer<ReactiveResilience4JCircuitBreakerFactory>} beans ({@link CustomizerScanner}) and its
 * Resilience4j properties, resolved by {@link SpringCloudCircuitBreakers}. Every CircuitBreaker filter's TimeLimiter
 * bounds what is listed after it: listed before a Retry, all its tries, so it shortens that layer's overall timeout;
 * listed after it, or on a route without Retry, each try, so it shortens the per-try timeout.
 */
public final class GatewayCollector {

    public static final String KIND = "spring-cloud-gateway";
    static final String KB = "spring-cloud-gateway";
    private static final String[] PREFIX = {"spring", "cloud", "gateway", "server", "webflux"};
    private static final String[] LEGACY_PREFIX = {"spring", "cloud", "gateway"};
    private static final String LB = "lb://";
    private static final String GATEWAY_TIMEOUT = "org.springframework.cloud.gateway.support.TimeoutException";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}:]*)(?::([^}]*))?}");
    private static final Set<String> PATH_REWRITES = Set.of("RewritePath", "PrefixPath", "SetPath");

    /** Positional arguments of the Retry shortcut form (RetryGatewayFilterFactory#shortcutFieldOrder). */
    private static final List<String> RETRY_SHORTCUT = List.of("retries", "statuses", "methods",
            "backoff.firstBackoff", "backoff.maxBackoff", "backoff.factor", "backoff.basedOnPreviousValue",
            "jitter.randomFactor", "timeout");
    private static final Set<String> RETRY_ARGS = Set.of("retries", "statuses", "methods", "series", "exceptions",
            "backoff.firstbackoff", "backoff.maxbackoff", "backoff.factor", "backoff.basedonpreviousvalue",
            "jitter.randomfactor", "timeout");

    /**
     * @param service the gateway's name, the {@code from} of every edge
     * @param edges   one per {@code lb://} route, in route order
     * @param notes   configuration that was found but not modelled, in discovery order
     */
    public record Result(String service, List<Edge> edges, List<String> notes) {
        public Result {
            edges = List.copyOf(edges);
            notes = List.copyOf(notes);
        }
    }

    /**
     * One filter as listed.
     *
     * @param args     argument name (relaxed-binding form, dotted for nested ones) to its value
     * @param where    e.g. {@code default-filters[1]} or {@code route vets-service filters[0]}
     * @param evidence {@code file:line} of the filter
     */
    private record Filter(String name, Map<String, Property> args, String where, String evidence) {}

    /** A mapping of the callee that a route reaches; {@code idempotent} is the mapping's own. */
    private record Operation(Mapping mapping, String to, Val<Boolean> idempotent) {
        String describe() {
            return to + " " + mapping.operation() + " at " + mapping.evidence();
        }
    }

    private final SpringProperties props;
    private final DefaultsKb kb;
    private final String[] prefix;
    private final Map<String, List<Mapping>> served;
    private final Map<String, OperationHint> overrides = new LinkedHashMap<>();
    private final Set<String> overridden = new LinkedHashSet<>();
    private final List<String> notes = new ArrayList<>();
    private final SpringCloudCircuitBreakers circuitBreakers;

    private GatewayCollector(SpringProperties props, DefaultsKb kb, String[] prefix, Map<String, List<Mapping>> served,
            Customizations customizations) {
        this.props = props;
        this.kb = kb;
        this.prefix = prefix;
        this.served = served;
        this.circuitBreakers = SpringCloudCircuitBreakers.of(props, customizations, kb);
    }

    private static String operationKey(String to, String operation) {
        return to + " " + operation;
    }

    /** @param serviceRoot the gateway's module directory, with {@code src/main/resources} */
    public static Result collect(Path serviceRoot) {
        return collect(serviceRoot, DefaultsKb.classpath());
    }

    public static Result collect(Path serviceRoot, DefaultsKb kb) {
        return collect(serviceRoot, Map.of(), null, kb);
    }

    /** @param fallbackName the gateway's name when {@code spring.application.name} is not set */
    public static Result collect(SpringProperties props, String fallbackName, DefaultsKb kb) {
        return collect(props, fallbackName, Map.of(), kb);
    }

    /**
     * @param served the request mappings of each callee whose code is known, by service name
     *               ({@link io.github.hasanyelaldi.plimsoll.collect.spring.RequestMappingScanner})
     */
    public static Result collect(Path serviceRoot, Map<String, List<Mapping>> served, DefaultsKb kb) {
        return collect(serviceRoot, served, null, kb);
    }

    /** @param hint the gateway's {@code edges-hint.yaml}, whose {@code operations} apply; or {@code null} */
    public static Result collect(Path serviceRoot, Map<String, List<Mapping>> served, EdgesHint hint, DefaultsKb kb) {
        return collect(SpringProperties.forService(serviceRoot), serviceRoot.getFileName().toString(), served, hint,
                CustomizerScanner.scan(serviceRoot, serviceRoot.resolve("src/main/java"), kb).get(Factory.REACTIVE),
                kb);
    }

    public static Result collect(SpringProperties props, String fallbackName, Map<String, List<Mapping>> served,
            DefaultsKb kb) {
        return collect(props, fallbackName, served, null, kb);
    }

    public static Result collect(SpringProperties props, String fallbackName, Map<String, List<Mapping>> served,
            EdgesHint hint, DefaultsKb kb) {
        return collect(props, fallbackName, served, hint, Customizations.notSearched(Factory.REACTIVE,
                "the gateway's Java sources were not searched for Customizer beans"), kb);
    }

    /** @param customizations what the gateway's {@code Customizer<ReactiveResilience4JCircuitBreakerFactory>} beans set */
    public static Result collect(SpringProperties props, String fallbackName, Map<String, List<Mapping>> served,
            EdgesHint hint, Customizations customizations, DefaultsKb kb) {
        String[] prefix = PREFIX;
        if (!configures(props, PREFIX) && configures(props, LEGACY_PREFIX)) {
            prefix = LEGACY_PREFIX;
        }
        GatewayCollector c = new GatewayCollector(props, kb, prefix, Map.copyOf(served), customizations);
        if (prefix == LEGACY_PREFIX) {
            c.notes.add("routes read from the legacy prefix spring.cloud.gateway.*; Spring Cloud Gateway 5 reads "
                    + "spring.cloud.gateway.server.webflux.*");
        } else if (configures(props, LEGACY_PREFIX)) {
            c.notes.add("spring.cloud.gateway.routes / default-filters ignored; "
                    + "spring.cloud.gateway.server.webflux.* is set and is the one read");
        }

        String service;
        Optional<Property> name = props.get("spring", "application", "name");
        if (name.isPresent() && !name.get().isPlaceholder() && name.get().text() != null) {
            service = name.get().text();
        } else {
            service = fallbackName;
            c.notes.add("spring.application.name not set; the gateway is named after its directory, " + fallbackName);
        }
        if (hint != null) {
            if (!hint.service().equals(service)) {
                throw new InvalidSpecException("edges hint is for service " + hint.service() + ", the gateway is "
                        + service);
            }
            for (OperationHint o : hint.operations()) {
                c.overrides.put(operationKey(o.to(), o.operation()), o);
            }
        }
        List<Edge> edges = c.edges(service);
        c.overrides.forEach((k, o) -> {
            if (!c.overridden.contains(k)) {
                c.notes.add(o.evidence() + ": operation " + k + " is not reached by any route; not applied");
            }
        });
        return new Result(service, edges, c.notes);
    }

    /** Whether {@code props} configure gateway routes or default filters, under either prefix. */
    public static boolean configuresGateway(SpringProperties props) {
        return configures(props, PREFIX) || configures(props, LEGACY_PREFIX);
    }

    private static boolean configures(SpringProperties props, String[] prefix) {
        return !props.indices(path(prefix, "routes")).isEmpty()
                || !props.indices(path(prefix, "default-filters")).isEmpty();
    }

    // ---- routes ----------------------------------------------------------

    private List<Edge> edges(String service) {
        List<Filter> defaults = filters(path(prefix, "default-filters"), "default-filters");
        List<Edge> edges = new ArrayList<>();
        for (int i : props.indices(path(prefix, "routes"))) {
            String[] route = path(prefix, "routes", "[" + i + "]");
            String routeEvidence = evidenceOf(route);
            String id = text(path(route, "id")).orElse("routes[" + i + "]");
            Optional<String> uri = text(path(route, "uri"));
            if (uri.isEmpty() || !uri.get().startsWith(LB)) {
                notes.add(routeEvidence + ": route " + id + " goes to " + uri.orElse("no uri")
                        + ", not to an lb:// service; no edge");
                continue;
            }
            Optional<String> callee = callee(uri.get().substring(LB.length()), id, routeEvidence);
            if (callee.isEmpty()) {
                continue;
            }
            String to = callee.get();
            List<Filter> filters = new ArrayList<>(defaults);
            filters.addAll(filters(path(route, "filters"), "route " + id + " filters"));
            edges.add(edge(service, to, id, route, filters));
        }
        return edges;
    }

    /**
     * The service of an {@code lb://} URI. Each {@code ${NAME:default}} is resolved to its default, the callee
     * when {@code NAME} is not set, with a note; a placeholder without a default leaves the callee unknown.
     */
    private Optional<String> callee(String host, String id, String routeEvidence) {
        Matcher m = PLACEHOLDER.matcher(host);
        StringBuilder resolved = new StringBuilder();
        List<String> names = new ArrayList<>();
        while (m.find()) {
            if (m.group(2) == null) {
                notes.add(routeEvidence + ": route " + id + " goes to " + LB + host + "; ${" + m.group(1)
                        + "} has no default, so the callee is not known; no edge");
                return Optional.empty();
            }
            names.add(m.group(1));
            m.appendReplacement(resolved, Matcher.quoteReplacement(m.group(2)));
        }
        m.appendTail(resolved);
        String to = resolved.toString();
        if (names.isEmpty()) {
            return Optional.of(host);
        }
        if (to.isEmpty() || to.contains("$") || to.contains("{") || to.contains("}")) {
            notes.add(routeEvidence + ": route " + id + " goes to " + LB + host
                    + "; the callee cannot be resolved from its placeholder defaults; no edge");
            return Optional.empty();
        }
        notes.add(routeEvidence + ": route " + id + " goes to " + LB + host + "; the callee is " + to
                + ", the placeholder default; setting " + String.join(", ", names) + " changes it");
        return Optional.of(to);
    }

    private Edge edge(String service, String to, String id, String[] route, List<Filter> filters) {
        Val<Duration> perTry = responseTimeout(id, route);
        List<Filter> retries = filters.stream().filter(f -> f.name().equals("Retry")).toList();
        List<Filter> breakers = filters.stream().filter(f -> f.name().equals("CircuitBreaker")).toList();
        for (Filter b : breakers.subList(Math.min(1, breakers.size()), breakers.size())) {
            notes.add(b.evidence() + ": CircuitBreaker" + quoted(b) + " (" + b.where() + ") on route " + id
                    + " is a further breaker; a layer carries one (ADR 0015), so only CircuitBreaker"
                    + quoted(breakers.get(0)) + " (" + breakers.get(0).where() + ") is listed");
        }
        if (!breakers.isEmpty() && !retries.isEmpty()) {
            notes.add("route " + id + ": a TimeLimiter timeout of CircuitBreaker" + quoted(breakers.get(0))
                    + " ends the request without a retry (the breaker answers 504, which Retry does not repeat)");
        }
        if (retries.size() > 1) {
            notes.add("route " + id + ": " + retries.size() + " Retry filters; listed default-filters first, "
                    + "their order in the gateway's filter chain is not checked");
        }

        Val<List<Operation>> operations = operations(to, id, route, filters);
        List<Layer> layers = new ArrayList<>();
        Set<Operation> retried = new LinkedHashSet<>();
        for (Filter r : retries) {
            Layer layer = retryLayer(r, perTry);
            if (operations.isKnown()) {
                Val<Set<String>> methods = retryMethods(r);
                if (methods.isKnown()) {
                    List<Operation> repeated = operations.value().stream()
                            .filter(o -> !o.mapping().method().isKnown()
                                    || methods.value().contains(o.mapping().method().value()))
                            .toList();
                    if (repeated.isEmpty()) {
                        String why = "Retry (" + r.where() + ", " + r.evidence() + ") repeats only "
                                + String.join(",", new TreeSet<>(methods.value())) + " (" + methods.evidence()
                                + "); route " + id + " serves " + String.join(", ",
                                        operations.value().stream().map(Operation::describe).toList());
                        layer = new Layer(KIND, noRetry(new Val<>(1, methods.source(), why), perTry),
                                Val.unknown("no retry"), conditions(Val.unknown(why)));
                    }
                    retried.addAll(repeated);
                } else {
                    retried.addAll(operations.value());
                }
            }
            layers.add(layer);
        }
        if (layers.isEmpty()) {
            String why = "no Retry filter on route " + id + " (" + evidenceOf(route) + ") or in default-filters";
            layers.add(new Layer(KIND, noRetry(Val.explicit(1, why), perTry), Val.unknown("no Retry filter"),
                    conditions(Val.unknown(why))));
        }
        for (Filter b : breakers) {
            timeLimiter(b, retries, filters, layers, id);
        }
        if (!breakers.isEmpty()) {
            Layer outer = layers.get(0);
            layers.set(0, new Layer(outer.kind(), outer.retry(), outer.overallTimeout(), outer.conditions(),
                    breaker(breakers.get(0), retries.isEmpty() ? null : retries.get(0), filters, id)));
        }
        Val<Boolean> idempotent;
        if (!operations.isKnown()) {
            idempotent = Val.unknown(operations.evidence());
        } else {
            List<Operation> judged = retried.isEmpty() ? operations.value() : List.copyOf(retried);
            idempotent = HttpMethods.all(judged.stream().map(Operation::idempotent).toList(), "no operation");
        }
        List<String> patterns = patterns(route);
        String operation = patterns.isEmpty() ? "route " + id : String.join(",", patterns);
        Val<Integer> fanout = Val.explicit(1, "route " + id + " (" + evidenceOf(route) + ") forwards each request it matches once");
        Val<String> choice = Val.explicit("requests of " + service, evidenceOf(path(prefix, "routes"))
                + ": a request takes the first route whose predicates match (ADR 0012), or one request handler of "
                + service + " (ADR 0022)");
        return new Edge(service, to, operation, idempotent, fanout, layers, choice);
    }

    /**
     * ADR 0015: a CircuitBreaker filter as the breaker of the route's outermost gateway layer. Filters run in the order
     * they are listed (checked by {@code GatewayRetryOracleTest}), so a breaker listed before that layer's Retry wraps
     * all tries and one listed after it counts each try. Its settings come from Spring Cloud CircuitBreaker (#18).
     */
    private CircuitBreaker breaker(Filter b, Filter retry, List<Filter> filters, String id) {
        String where = "CircuitBreaker (" + b.where() + ", " + b.evidence() + ")";
        Property nameArg = breakerName(b);
        Val<String> name = nameArg == null || nameArg.text() == null
                ? Val.unknown(where + " has no name argument")
                : nameArg.isPlaceholder() ? Val.unknown(nameArg.evidence() + ": placeholder " + nameArg.text()
                        + " depends on the environment") : Val.explicit(nameArg.text(), nameArg.evidence());
        Val<CircuitBreaker.Position> position;
        if (retry == null) {
            position = Val.unknown("no Retry filter on route " + id + ", so both positions count the same calls");
        } else {
            boolean outer = filters.indexOf(b) < filters.indexOf(retry);
            position = Val.explicit(outer ? CircuitBreaker.Position.WRAPS_ALL_TRIES : CircuitBreaker.Position.EACH_TRY,
                    where + " is listed " + (outer ? "before" : "after") + " Retry (" + retry.where() + ", "
                            + retry.evidence() + "); filters run in list order, default-filters first");
        }
        BreakerConfig c = name.isKnown() ? circuitBreakers.resolve(name.value()).breaker() : null;
        if (c == null) {
            String why = where + ": its settings depend on its name, which is not known";
            return new CircuitBreaker(name, position, Val.unknown(why), Val.unknown(why), Val.unknown(why),
                    Val.unknown(why), Val.unknown(why));
        }
        return new CircuitBreaker(name, position, c.failureRateThreshold(), c.slidingWindowType(),
                c.slidingWindowSize(), c.minimumNumberOfCalls(), c.waitDurationInOpenState());
    }

    /**
     * The TimeLimiter of CircuitBreaker {@code b} bounds every filter listed after it: a Retry listed after it has
     * all its tries bounded (the layer's overall timeout); a Retry listed before it, or a route without Retry, has
     * each try bounded (the per-try timeout). Layer {@code i} is the one of {@code retries.get(i)}.
     */
    private void timeLimiter(Filter b, List<Filter> retries, List<Filter> filters, List<Layer> layers, String id) {
        String where = "CircuitBreaker" + quoted(b) + " (" + b.where() + ", " + b.evidence() + ")";
        Property nameArg = breakerName(b);
        Val<Duration> limit = nameArg == null || nameArg.text() == null || nameArg.isPlaceholder()
                ? Val.unknown(where + ": its TimeLimiter depends on its name, which is not known")
                : circuitBreakers.resolve(nameArg.text()).timeLimit();
        String said = limit.isKnown() ? Durations.format(limit.value()) : "UNKNOWN";
        for (int i = 0; i < layers.size(); i++) {
            Layer l = layers.get(i);
            Filter retry = retries.isEmpty() ? null : retries.get(i);
            boolean wraps = retry != null && filters.indexOf(b) < filters.indexOf(retry);
            if (wraps) {
                layers.set(i, new Layer(l.kind(), l.retry(), shorter(l.overallTimeout(), limit), l.conditions(),
                        l.breaker()));
            } else {
                RetryPolicy r = l.retry();
                layers.set(i, new Layer(l.kind(), new RetryPolicy(r.totalAttempts(), shorter(r.perTryTimeout(), limit),
                        r.initialBackoff(), r.multiplier(), r.maxBackoff(), r.jitter(), r.retryOn()), l.overallTimeout(),
                        l.conditions(), l.breaker()));
            }
            if (limit.isKnown() && Durations.isUnlimited(limit.value())) {
                continue;
            }
            notes.add("route " + id + ": the TimeLimiter (" + said + ") of " + where + " bounds "
                    + (retry == null ? "the request, so it caps the per-try timeout"
                            : wraps ? "all tries of Retry (" + retry.where() + "), so it caps that layer's overall timeout"
                            : "each try of Retry (" + retry.where() + "), so it caps the per-try timeout"));
        }
    }

    /** The shorter of two timeouts; UNKNOWN when either is, since the shorter one cannot be told. */
    private static Val<Duration> shorter(Val<Duration> current, Val<Duration> limit) {
        if (!current.isKnown() || !limit.isKnown()) {
            return Val.unknown((current.isKnown() ? limit : current).evidence());
        }
        if (limit.value().compareTo(current.value()) >= 0) {
            return current;
        }
        return new Val<>(limit.value(), limit.source(), limit.evidence()
                + (Durations.isUnlimited(current.value()) ? "" : " (shorter than " + Durations.format(current.value())
                        + ", " + current.evidence() + ")"));
    }

    /** The {@code name} argument; in the shortcut form {@code CircuitBreaker=cb} it is the first positional one. */
    private static Property breakerName(Filter b) {
        return b.args().containsKey("name") ? b.args().get("name") : b.args().get("genkey0");
    }

    private static String quoted(Filter b) {
        Property name = breakerName(b);
        return name != null && name.text() != null ? " '" + name.text() + "'" : "";
    }

    /** The callee's mappings that the route reaches, or UNKNOWN saying why they cannot be told. */
    private Val<List<Operation>> operations(String to, String id, String[] route, List<Filter> filters) {
        String here = "route " + id + " (" + evidenceOf(route) + ")";
        List<Mapping> mappings = served.get(to);
        if (mappings == null) {
            return Val.unknown(here + " does not say which HTTP methods it serves; the request mappings of " + to
                    + " are not known");
        }
        int strip = 0;
        for (Filter f : filters) {
            if (PATH_REWRITES.contains(f.name())) {
                return Val.unknown(here + ": " + f.name() + " (" + f.evidence() + ") rewrites the path, which is not "
                        + "modelled; the operations of " + to + " it reaches are not known");
            }
            if (f.name().equals("StripPrefix")) {
                // StripPrefix=2 is stored under its positional key, _genkey_0 in relaxed form
                Property parts = f.args().containsKey("parts") ? f.args().get("parts") : f.args().get("genkey0");
                if (parts == null || parts.isPlaceholder() || parts.text() == null
                        || !parts.text().strip().matches("\\d+")) {
                    return Val.unknown(here + ": StripPrefix (" + f.evidence() + ") without a literal parts count");
                }
                strip += Integer.parseInt(parts.text().strip());
            }
        }
        List<String> patterns = patterns(route);
        if (patterns.isEmpty()) {
            return Val.unknown(here + " has no Path predicate");
        }
        for (String p : patterns) {
            if (!p.matches("(/[^/{}*?]+)*(/\\*\\*)?")) {
                return Val.unknown(here + ": Path " + p + " is not modelled (only literal segments with an optional "
                        + "trailing /**)");
            }
        }
        Optional<Set<String>> allowed = methodPredicate(route);
        int stripped = strip;
        List<Operation> out = new ArrayList<>();
        for (Mapping m : mappings) {
            boolean reached = patterns.stream().anyMatch(p -> reaches(p, stripped, m.path()));
            boolean method = allowed.isEmpty() || !m.method().isKnown() || allowed.get().contains(m.method().value());
            if (reached && method) {
                out.add(operation(m, to));
            }
        }
        if (out.isEmpty()) {
            return Val.unknown(here + " reaches none of the " + mappings.size() + " request mappings of " + to);
        }
        return Val.explicit(out, here);
    }

    private Operation operation(Mapping m, String to) {
        OperationHint o = overrides.get(operationKey(to, m.operation()));
        if (o != null) {
            overridden.add(operationKey(to, m.operation()));
            return new Operation(m, to, Val.explicit(o.idempotent().value(), to + " " + m.operation() + " ("
                    + m.evidence() + ") idempotent: " + o.idempotent().value() + ", " + o.idempotent().evidence()));
        }
        String where = to + " " + m.path() + ", " + m.evidence();
        Val<Boolean> idempotent = m.method().isKnown() ? HttpMethods.idempotent(m.method().value(), where, kb)
                : Val.unknown(to + " " + m.operation() + ": " + m.method().evidence());
        return new Operation(m, to, idempotent);
    }

    /**
     * Whether a request matching {@code pattern} (literal segments, optionally ending in {@code /**}) can reach
     * {@code path} once its first {@code strip} segments are removed. A {@code {variable}} or {@code *} segment of the
     * mapping matches any one segment.
     */
    static boolean reaches(String pattern, int strip, String path) {
        boolean rest = pattern.endsWith("/**");
        List<String> literal = segments(rest ? pattern.substring(0, pattern.length() - 3) : pattern);
        List<String> target = segments(path);
        if (strip > literal.size()) {
            return rest;
        }
        List<String> left = literal.subList(strip, literal.size());
        if (target.size() < left.size() || (!rest && target.size() != left.size())) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            String t = target.get(i);
            if (!t.equals(left.get(i)) && !t.equals("*") && !(t.startsWith("{") && t.endsWith("}"))) {
                return false;
            }
        }
        return true;
    }

    private static List<String> segments(String path) {
        return List.of(path.split("/")).stream().filter(s -> !s.isEmpty()).toList();
    }

    /** The methods of a {@code Method} predicate, if the route has one. */
    private Optional<Set<String>> methodPredicate(String[] route) {
        for (int i : props.indices(path(route, "predicates"))) {
            String[] p = path(route, "predicates", "[" + i + "]");
            Optional<Property> shortcut = props.get(p);
            List<String> methods = new ArrayList<>();
            if (shortcut.isPresent() && shortcut.get().text() != null) {
                String text = shortcut.get().text();
                int eq = text.indexOf('=');
                if (eq > 0 && text.substring(0, eq).strip().equals("Method")) {
                    methods.addAll(split(text.substring(eq + 1)));
                }
            } else if (text(path(p, "name")).filter("Method"::equals).isPresent()) {
                props.under(path(p, "args")).forEach(a -> methods.addAll(a.values()));
            }
            if (!methods.isEmpty()) {
                return Optional.of(new TreeSet<>(methods.stream().map(m -> m.toUpperCase(Locale.ROOT)).toList()));
            }
        }
        return Optional.empty();
    }

    /** The {@code Path} patterns of the route. */
    private List<String> patterns(String[] route) {
        List<String> patterns = new ArrayList<>();
        for (int i : props.indices(path(route, "predicates"))) {
            String[] p = path(route, "predicates", "[" + i + "]");
            Optional<Property> shortcut = props.get(p);
            if (shortcut.isPresent() && shortcut.get().text() != null) {
                String text = shortcut.get().text();
                int eq = text.indexOf('=');
                if (eq > 0 && text.substring(0, eq).strip().equals("Path")) {
                    split(text.substring(eq + 1)).forEach(patterns::add);
                }
            } else if (text(path(p, "name")).filter("Path"::equals).isPresent()) {
                String[] args = path(p, "args");
                for (Property a : props.under(args)) {
                    if (a.path().subList(args.length, a.path().size()).stream().noneMatch(s -> s.startsWith("["))) {
                        patterns.addAll(a.values());
                    }
                }
            }
        }
        return patterns;
    }

    // ---- filters ---------------------------------------------------------

    private List<Filter> filters(String[] list, String where) {
        List<Filter> out = new ArrayList<>();
        for (int i : props.indices(list)) {
            String[] f = path(list, "[" + i + "]");
            String here = where + "[" + i + "]";
            Optional<Property> shortcut = props.get(f);
            if (shortcut.isPresent() && shortcut.get().text() != null) {
                out.add(shortcut(shortcut.get(), here));
                continue;
            }
            Optional<String> name = text(path(f, "name"));
            if (name.isEmpty()) {
                throw new InvalidSpecException(evidenceOf(f) + ": filter " + here + " has no name");
            }
            Map<String, Property> args = new LinkedHashMap<>();
            String[] argsPath = path(f, "args");
            for (Property a : props.under(argsPath)) {
                List<String> rest = a.path().subList(argsPath.length, a.path().size());
                if (rest.stream().noneMatch(s -> s.startsWith("["))) {
                    args.put(key(rest), a);
                }
            }
            out.add(new Filter(name.get(), args, here, evidenceOf(f)));
        }
        return out;
    }

    /** {@code Name=a,b,c} (positional) or {@code Name=key=value,key=value}. */
    private Filter shortcut(Property p, String where) {
        String text = p.text().strip();
        int eq = text.indexOf('=');
        String name = eq < 0 ? text : text.substring(0, eq).strip();
        List<String> values = eq < 0 ? List.of() : split(text.substring(eq + 1));
        Map<String, Property> args = new LinkedHashMap<>();
        boolean named = !values.isEmpty() && values.stream().allMatch(v -> v.contains("="));
        for (int i = 0; i < values.size(); i++) {
            String v = values.get(i);
            String argName;
            String argValue;
            if (named) {
                argName = v.substring(0, v.indexOf('=')).strip();
                argValue = v.substring(v.indexOf('=') + 1).strip();
            } else if (name.equals("Retry")) {
                if (i >= RETRY_SHORTCUT.size()) {
                    throw new InvalidSpecException(p.evidence() + ": Retry shortcut takes at most "
                            + RETRY_SHORTCUT.size() + " arguments, got " + values.size());
                }
                argName = RETRY_SHORTCUT.get(i);
                argValue = v;
            } else {
                argName = "_genkey_" + i;
                argValue = v;
            }
            args.put(key(List.of(argName.split("\\."))),
                    new Property(List.of(argName), argValue, null, p.evidence() + " (" + argName + ")"));
        }
        return new Filter(name, args, where, p.evidence());
    }

    // ---- Retry -----------------------------------------------------------

    private Layer retryLayer(Filter f, Val<Duration> perTry) {
        Property exceptions = f.args().get("exceptions");
        if (exceptions != null && !exceptions.isPlaceholder() && perTry.isKnown()
                && !Durations.isUnlimited(perTry.value())
                && exceptions.values().stream().noneMatch(e -> e.strip().equals(GATEWAY_TIMEOUT))) {
            notes.add(exceptions.evidence() + ": Retry (" + f.where() + ") exceptions leave out " + GATEWAY_TIMEOUT
                    + ", so a try that hits the response timeout (" + perTry.evidence() + ") ends the request "
                    + "without a retry; the per-try budget is an upper bound");
        }
        String filter = "Retry (" + f.where() + ", " + f.evidence() + ")";
        for (String arg : f.args().keySet()) {
            if (!RETRY_ARGS.contains(arg)) {
                notes.add(f.evidence() + ": Retry argument '" + arg + "' is not modelled");
            }
        }
        Val<Integer> retries = arg(f, "retries", GatewayCollector::retries, Integer::valueOf);
        Val<Integer> attempts = retries.isKnown()
                ? new Val<>(retries.value() + 1, retries.source(),
                        filter + ": retries " + retries.value() + " + 1; " + retries.evidence())
                : Val.unknown(filter + ": retries not known: " + retries.evidence());

        Val<Duration> initial;
        Val<Double> multiplier;
        Val<Duration> maxBackoff;
        boolean backoff = f.args().keySet().stream().anyMatch(k -> k.startsWith("backoff."));
        if (backoff) {
            initial = arg(f, "backoff.firstbackoff", p -> duration(p), GatewayCollector::kbDuration);
            multiplier = arg(f, "backoff.factor", GatewayCollector::factor, Double::valueOf);
            maxBackoff = Optional.ofNullable(f.args().get("backoff.maxbackoff"))
                    .map(p -> p.isPlaceholder() ? GatewayCollector.<Duration>placeholder(p)
                            : Val.explicit(duration(p), p.evidence()))
                    .orElseGet(() -> Val.unknown(filter + ": backoff without maxBackoff has no cap"));
        } else {
            Optional<DefaultsKb.Entry> off = kb.lookup(KB, "retry.backoff").filter(e -> e.value().equals("disabled"));
            if (off.isPresent()) {
                String why = filter + ": no backoff, retries follow each other without waiting; "
                        + off.get().evidence();
                initial = new Val<>(Duration.ZERO, Source.LIBRARY_DEFAULT, why);
                multiplier = new Val<>(1.0, Source.LIBRARY_DEFAULT, why);
                maxBackoff = new Val<>(Duration.ZERO, Source.LIBRARY_DEFAULT, why);
            } else {
                String why = filter + ": backoff not set; no verified " + KB + " default for retry.backoff";
                initial = Val.unknown(why);
                multiplier = Val.unknown(why);
                maxBackoff = Val.unknown(why);
            }
        }

        Val<Boolean> jitter;
        Property randomFactor = f.args().get("jitter.randomfactor");
        if (randomFactor != null) {
            jitter = randomFactor.isPlaceholder() ? placeholder(randomFactor)
                    : Val.explicit(randomFactor(randomFactor) > 0, randomFactor.evidence());
        } else {
            jitter = kb.lookup(KB, "retry.jitter").filter(e -> e.value().equals("disabled"))
                    .map(e -> new Val<>(false, Source.LIBRARY_DEFAULT, filter + ": jitter not set; " + e.evidence()))
                    .orElseGet(() -> Val.unknown(filter + ": jitter not set; no verified " + KB
                            + " default for retry.jitter"));
        }

        Val<Duration> overall;
        Property timeout = f.args().get("timeout");
        if (timeout != null) {
            overall = timeout.isPlaceholder() ? placeholder(timeout) : Val.explicit(duration(timeout), timeout.evidence());
        } else {
            overall = kb.defaultOr(KB, "retry.timeout", GatewayCollector::kbTimeout, filter + ": timeout not set");
        }

        RetryPolicy retry = new RetryPolicy(attempts, perTry, initial, multiplier, maxBackoff, jitter,
                retryOn(f, filter));
        return new Layer(KIND, retry, overall, conditions(retry.retryOn()));
    }

    /** Status codes and series (combined with OR), exceptions, and the methods all of them apply to. */
    private Val<Set<String>> retryOn(Filter f, String filter) {
        Set<String> on = new TreeSet<>();
        List<String> evidence = new ArrayList<>();
        Source source = Source.EXPLICIT;
        for (String[] part : List.of(new String[] {"statuses", "status "}, new String[] {"series", "series "},
                new String[] {"exceptions", ""}, new String[] {"methods", "method "})) {
            String arg = part[0];
            Property p = f.args().get(arg);
            if (p != null) {
                if (p.isPlaceholder()) {
                    return placeholder(p);
                }
                p.values().forEach(v -> on.add(part[1] + (arg.equals("exceptions") ? v : v.toUpperCase(Locale.ROOT))));
                evidence.add(p.evidence() + " (" + arg + ")");
                continue;
            }
            Optional<DefaultsKb.Entry> e = kb.lookup(KB, "retry." + arg);
            if (e.isEmpty()) {
                return Val.unknown(filter + ": " + arg + " not set; no verified " + KB + " default for retry." + arg);
            }
            if (!e.get().value().equals("none")) {
                split(e.get().value()).forEach(v -> on.add(part[1] + v));
            }
            evidence.add(arg + " not set; " + e.get().evidence());
            source = Source.LIBRARY_DEFAULT;
        }
        return new Val<>(Set.copyOf(on), source, filter + ": " + String.join("; ", evidence));
    }

    /**
     * ADR 0014: the failure classes of a Retry filter's conditions, and what the gateway answers once it gives up.
     * {@code method} entries are skipped: a route whose method is not repeated already has one try. A numeric status
     * maps by its code.
     */
    private RetryConditions conditions(Val<Set<String>> on) {
        return new RetryConditions(kb.retried(KB, on, c -> {
            if (c.startsWith("method ")) {
                return Set.of();
            }
            Matcher m = Pattern.compile("status (\\d{3})").matcher(c);
            return m.matches() ? FailureClass.status(Integer.parseInt(m.group(1))).map(Set::of).orElse(Set.of()) : null;
        }), kb.givesUpAs(KB));
    }

    /** The methods a Retry filter repeats: its {@code methods}, or the default. */
    private Val<Set<String>> retryMethods(Filter f) {
        Property p = f.args().get("methods");
        if (p != null) {
            return p.isPlaceholder() ? placeholder(p)
                    : Val.explicit(Set.copyOf(p.values().stream().map(v -> v.toUpperCase(Locale.ROOT)).toList()),
                            p.evidence() + " (methods)");
        }
        return kb.defaultOr(KB, "retry.methods", v -> Set.copyOf(split(v)), "methods not set");
    }

    /**
     * The gateway HTTP client's response timeout, which bounds each try, as {@code NettyRoutingFilter} picks it
     * ({@code GatewayTimeoutOracleTest}): the route's {@code metadata.response-timeout} in milliseconds, where a
     * negative value means none and a value that is not a number is ignored; else
     * {@code httpclient.response-timeout}; else none (ADR 0011). A connect timeout bounds only connection setup and
     * is noted, not modelled.
     */
    private Val<Duration> responseTimeout(String id, String[] route) {
        String name = String.join(".", path(prefix, "httpclient", "response-timeout"));
        for (String connect : List.of(String.join(".", path(prefix, "httpclient", "connect-timeout")),
                "metadata.connect-timeout of route " + id)) {
            Optional<Property> c = connect.startsWith("metadata")
                    ? props.get(path(route, "metadata", "connect-timeout"))
                    : props.get(path(prefix, "httpclient", "connect-timeout"));
            c.ifPresent(p -> notes.add(p.evidence() + ": " + connect + " bounds connection setup only, not a "
                    + "try; not modelled"));
        }
        Optional<Property> perRoute = props.get(path(route, "metadata", "response-timeout"));
        if (perRoute.isPresent()) {
            Property p = perRoute.get();
            if (p.isPlaceholder()) {
                return placeholder(p);
            }
            Optional<Long> millis = millis(p);
            if (millis.isPresent() && millis.get() < 0) {
                return Val.explicit(Durations.UNLIMITED, p.evidence() + " (metadata.response-timeout of route " + id
                        + " is " + millis.get() + "; a negative value switches the response timeout off)");
            }
            if (millis.isPresent()) {
                return Val.explicit(Duration.ofMillis(millis.get()), p.evidence()
                        + " (metadata.response-timeout of route " + id + ", in milliseconds)");
            }
            notes.add(p.evidence() + ": metadata.response-timeout of route " + id + " is not a number of "
                    + "milliseconds (" + p.text() + "); the gateway ignores it and uses " + name);
        }
        Optional<Property> global = props.get(path(prefix, "httpclient", "response-timeout"));
        if (global.isPresent()) {
            return global.get().isPlaceholder() ? placeholder(global.get())
                    : Val.explicit(duration(global.get()), global.get().evidence() + " (" + name + ")");
        }
        return kb.defaultOr(KB, "httpclient.response-timeout", GatewayCollector::kbTimeout, name + " not set");
    }

    /** A metadata value as {@code NettyRoutingFilter#getLong} reads it, or empty when it is not a number. */
    private static Optional<Long> millis(Property p) {
        try {
            return p.text() == null ? Optional.empty() : Optional.of(Long.parseLong(p.text().strip()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    // ---- values ----------------------------------------------------------

    /** A Retry argument, or its default from the knowledge base. */
    private <T> Val<T> arg(Filter f, String name, Function<Property, T> parse, Function<String, T> parseKb) {
        Property p = f.args().get(name);
        if (p != null) {
            return p.isPlaceholder() ? placeholder(p) : Val.explicit(parse.apply(p), p.evidence());
        }
        String kbName = switch (name) {
            case "backoff.firstbackoff" -> "retry.backoff.firstBackoff";
            default -> "retry." + name;
        };
        return kb.defaultOr(KB, kbName, parseKb, name + " not set");
    }

    private Optional<String> text(String[] path) {
        return props.get(path).map(Property::text);
    }

    private String evidenceOf(String[] path) {
        return props.under(path).stream().map(Property::evidence).findFirst()
                .or(() -> props.get(path).map(Property::evidence))
                .orElse(String.join(".", path));
    }

    private static String key(List<String> segments) {
        return String.join(".", segments.stream().map(s -> s.replace("-", "").replace("_", "")
                .toLowerCase(Locale.ROOT)).toList());
    }

    private static String[] path(String[] prefix, String... more) {
        String[] out = new String[prefix.length + more.length];
        System.arraycopy(prefix, 0, out, 0, prefix.length);
        System.arraycopy(more, 0, out, prefix.length, more.length);
        return out;
    }

    private static List<String> split(String text) {
        return List.of(text.split(",")).stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    private static RetryPolicy noRetry(Val<Integer> attempts, Val<Duration> perTry) {
        return new RetryPolicy(attempts, perTry, Val.unknown("no retry"), Val.unknown("no retry"),
                Val.unknown("no retry"), Val.unknown("no retry"), Val.unknown("no retry"));
    }

    private static <T> Val<T> placeholder(Property p) {
        return Val.unknown(p.evidence() + ": placeholder " + p.text() + " depends on the environment");
    }

    private static int retries(Property p) {
        try {
            int n = Integer.parseInt(scalar(p));
            if (n > 0) {
                return n;
            }
        } catch (NumberFormatException e) {
            // falls through to the error below
        }
        throw invalid(p, "an integer greater than 0");
    }

    private static double factor(Property p) {
        try {
            double v = Double.parseDouble(scalar(p));
            if (v >= 1) {
                return v;
            }
        } catch (NumberFormatException e) {
            // falls through to the error below
        }
        throw invalid(p, "a number of at least 1");
    }

    private static double randomFactor(Property p) {
        try {
            double v = Double.parseDouble(scalar(p));
            if (v >= 0 && v <= 1) {
                return v;
            }
        } catch (NumberFormatException e) {
            // falls through to the error below
        }
        throw invalid(p, "a number between 0 and 1");
    }

    private static Duration duration(Property p) {
        return SpringDurations.parse(scalar(p)).filter(d -> !d.isNegative())
                .orElseThrow(() -> invalid(p, "a duration such as 100ms"));
    }

    private static Duration kbTimeout(String text) {
        return Durations.parseTimeout(text).orElseGet(() -> kbDuration(text));
    }

    private static Duration kbDuration(String text) {
        return SpringDurations.parse(text).orElseThrow(() -> new IllegalStateException("kb duration " + text));
    }

    private static String scalar(Property p) {
        if (p.text() == null) {
            throw invalid(p, "a single value");
        }
        return p.text().strip();
    }

    private static InvalidSpecException invalid(Property p, String expected) {
        return new InvalidSpecException(p.evidence() + ": " + String.join(".", p.path()) + " must be " + expected
                + ", got " + (p.text() != null ? p.text() : p.items()));
    }
}
