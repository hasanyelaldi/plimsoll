package io.github.hasanyelaldi.plimsoll.collect.http;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Finds the outbound HTTP requests a service makes in code, with JavaParser, so that they can become edges without
 * an {@code edges-hint.yaml} entry (#37).
 *
 * <ul>
 *   <li>A <b>request</b> is a {@code WebClient} / {@code RestClient} chain ({@code .get()}, ... or
 *       {@code .method(HttpMethod.X)} directly followed by {@code .uri(...)}) or a {@code RestTemplate} call
 *       ({@code getForObject}, {@code postForEntity}, {@code exchange(url, HttpMethod.X, ...)}, ...).
 *   <li>Its <b>URI</b> is folded from string literals, {@code +}, {@code URI.create(...)}, local variables and
 *       fields initialised with them, and calls to a method of the same class whose body is a single
 *       {@code return}, with its parameters bound to the call's arguments (one level, #55). A field assigned elsewhere in its class still gives its initial value, and
 *       the evidence names each assignment. A local variable assigned in its method, such as a URL chosen in
 *       {@code if}/{@code else} branches, gives one request per value (its initializer, unless {@code ""} or
 *       {@code null}, and each assignment) when every value folds to a host; they are alternatives (#137). Anything else, such as a host looked up with {@code DiscoveryClient},
 *       leaves the host UNKNOWN.
 *   <li>Its <b>client</b> is traced back from the receiver: built in place ({@code WebClient.builder()},
 *       {@code new RestTemplate()}) or injected (a constructor parameter, or a field the class never assigns). An
 *       injected client is load-balanced when the module declares only {@code @LoadBalanced} beans of its type, or
 *       when the injection point itself is {@code @LoadBalanced}.
 * </ul>
 *
 * Types are matched by simple name ({@code WebClient.Builder}, {@code RestTemplate}); nothing is resolved across
 * files except the module's {@code @Bean} methods.
 *
 * <p>Each request lists the <b>request handlers</b> it may run under (ADR 0022): the module's methods annotated
 * {@code @RequestMapping}, {@code @GetMapping}, ... from which its enclosing method can be reached through calls in
 * the module. A call is matched by method name and number of arguments, whatever the receiver, which may find more
 * handlers than really run it, never fewer. A mapping on an interface method without a body is served by the
 * methods of that name and arity; methods of a {@code @FeignClient} interface are clients, not handlers. A search
 * that goes deeper than {@value #MAX_DEPTH} calls reaches every method.
 *
 * <p>Each request also lists the <b>startup callbacks</b> that reach it the same way (#54): an
 * {@code @EventListener} or {@code ApplicationListener#onApplicationEvent} for an {@code Application*Event}, a
 * {@code @PostConstruct} method, {@code ApplicationRunner} / {@code CommandLineRunner#run},
 * {@code SmartInitializingSingleton#afterSingletonsInstantiated}, and a {@code @Bean} method returning an
 * {@code ApplicationRunner} or {@code CommandLineRunner}. Past {@value #MAX_DEPTH} calls their search stops, so a
 * request is marked only when a callback is known to reach it.
 */
public final class ClientCallScanner {

    /**
     * One request in code.
     *
     * @param qualifiedMethod the enclosing {@code Class#method}, {@code Class#<init>} for a constructor
     * @param client          {@code WebClient}, {@code RestClient} or {@code RestTemplate}; null when the receiver's
     *                        type is not known
     * @param loadBalanced    whether the client goes through Spring Cloud LoadBalancer
     * @param method          the HTTP method, e.g. {@code GET}
     * @param host            the URI's host, e.g. {@code customers-service}
     * @param path            the URI's path without query, unresolved parts as {@code {name}} or {@code {?}}
     * @param uri             the URI argument as written
     * @param resilience4j    Resilience4j annotations on the enclosing method or class, with {@code file:line}
     * @param evidence        {@code file:line} of the request
     * @param handlers        the request handlers that may reach it, {@code Class#method} to the {@code file:line} of
     *                        its mapping annotation, sorted; empty when no handler reaches it (ADR 0022)
     * @param built           how the injected {@code RestTemplate} bean is built (#136); null when the client is not
     *                        an injected RestTemplate bean of the module
     * @param branch          when the URI comes from a local variable assigned in several places (#137), the value
     *                        this request uses, e.g. {@code requestUrl at RebookServiceImpl.java:297}; the requests
     *                        of one call site with different branches are alternatives. Null otherwise
     * @param startup         the startup callbacks that reach it (#54), such as an {@code @EventListener} on an
     *                        {@code Application*Event}, {@code Class#method} to the {@code file:line} of what makes
     *                        it one, sorted; empty when none does
     */
    public record ClientCall(String qualifiedMethod, String client, Val<Boolean> loadBalanced, Val<String> method,
            Val<String> host, String path, String uri, List<String> resilience4j, String evidence,
            Map<String, String> handlers, Construction built, String branch, Map<String, String> startup) {
        public ClientCall {
            resilience4j = List.copyOf(resilience4j);
            handlers = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(handlers));
            startup = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(startup));
        }

        /** A request no startup callback reaches. */
        public ClientCall(String qualifiedMethod, String client, Val<Boolean> loadBalanced, Val<String> method,
                Val<String> host, String path, String uri, List<String> resilience4j, String evidence,
                Map<String, String> handlers, Construction built, String branch) {
            this(qualifiedMethod, client, loadBalanced, method, host, path, uri, resilience4j, evidence, handlers,
                    built, branch, Map.of());
        }

        /** A request whose URI does not branch. */
        public ClientCall(String qualifiedMethod, String client, Val<Boolean> loadBalanced, Val<String> method,
                Val<String> host, String path, String uri, List<String> resilience4j, String evidence,
                Map<String, String> handlers, Construction built) {
            this(qualifiedMethod, client, loadBalanced, method, host, path, uri, resilience4j, evidence, handlers,
                    built, null);
        }

        /** A request whose client's construction is not known. */
        public ClientCall(String qualifiedMethod, String client, Val<Boolean> loadBalanced, Val<String> method,
                Val<String> host, String path, String uri, List<String> resilience4j, String evidence,
                Map<String, String> handlers) {
            this(qualifiedMethod, client, loadBalanced, method, host, path, uri, resilience4j, evidence, handlers,
                    null);
        }

        /** A request no handler reaches. */
        public ClientCall(String qualifiedMethod, String client, Val<Boolean> loadBalanced, Val<String> method,
                Val<String> host, String path, String uri, List<String> resilience4j, String evidence) {
            this(qualifiedMethod, client, loadBalanced, method, host, path, uri, resilience4j, evidence, Map.of());
        }

        /** {@code GET /owners/{ownerId}}, or the path alone when the method is not known. */
        public String operation() {
            return method.isKnown() ? method.value() + " " + path : path;
        }
    }

    private static final JavaParser PARSER =
            new JavaParser(new ParserConfiguration().setLanguageLevel(LanguageLevel.JAVA_21));
    private static final Set<String> CLIENT_TYPES =
            Set.of("WebClient", "WebClient.Builder", "RestClient", "RestClient.Builder", "RestTemplate");
    private static final Set<String> FLUENT_CLIENTS = Set.of("WebClient", "RestClient");
    private static final Map<String, String> TEMPLATE_METHODS = Map.ofEntries(
            Map.entry("getForObject", "GET"), Map.entry("getForEntity", "GET"), Map.entry("headForHeaders", "HEAD"),
            Map.entry("postForObject", "POST"), Map.entry("postForEntity", "POST"),
            Map.entry("postForLocation", "POST"), Map.entry("put", "PUT"), Map.entry("patchForObject", "PATCH"),
            Map.entry("delete", "DELETE"), Map.entry("optionsForAllow", "OPTIONS"), Map.entry("exchange", ""),
            Map.entry("execute", ""));
    private static final String LOAD_BALANCED = "org.springframework.cloud.client.loadbalancer.LoadBalanced";
    private static final String R4J = "io.github.resilience4j.";
    private static final Set<String> R4J_ANNOTATIONS =
            Set.of("Retry", "CircuitBreaker", "TimeLimiter", "Bulkhead", "RateLimiter");
    private static final Pattern URL =
            Pattern.compile("[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#:{}\\s]+)((?::\\d+)?[/?#].*|:\\d+)?", Pattern.DOTALL);
    private static final int MAX_DEPTH = 8;

    private record Unit(CompilationUnit cu, String file) {}

    /**
     * How a {@code RestTemplate} bean is built (#136). The scanner only records what the code says; which timeouts
     * that gives is the collector's call.
     *
     * @param kind     {@code NEW}: {@code new RestTemplate()}; {@code BUILDER}: a {@code RestTemplateBuilder} chain
     *                 ending in {@code build()}; {@code OTHER}: anything else
     * @param connect  a literal connect timeout given to the builder, null if none
     * @param read     a literal read timeout given to the builder, null if none
     * @param evidence what was found, with {@code file:line}
     */
    public record Construction(Kind kind, Duration connect, Duration read, String evidence) {
        /** See {@link Construction}. */
        public enum Kind { NEW, BUILDER, OTHER }

        static Construction other(String evidence) {
            return new Construction(Kind.OTHER, null, null, evidence);
        }
    }

    /** A {@code @Bean} method returning a client type; {@code built} only for a RestTemplate. */
    private record Bean(String type, boolean loadBalanced, String evidence, Construction built) {}

    /** Builder calls that set or change the request factory, so its timeouts are not the ones written. */
    private static final Set<String> FACTORY_CALLS = Set.of("requestFactory", "requestFactoryBuilder",
            "detectRequestFactory", "requestFactorySettings", "clientSettings", "customizers",
            "additionalCustomizers");

    private enum Origin { LOCAL, INJECTED, UNTRACED }

    /** Where a client value comes from; {@code type} is its declared or built type, null when not known. */
    private record Trace(String type, Origin origin, boolean loadBalancedAnnotation, String evidence) {
        static Trace untraced(String type, String evidence) {
            return new Trace(type, Origin.UNTRACED, false, evidence);
        }
    }

    /** A literal piece of a URI, or a hole written as {@code {name}} / {@code {?}}. */
    private record Part(String text, boolean literal) {}

    private static final String MAPPING = "org.springframework.web.bind.annotation.";
    private static final Set<String> MAPPINGS = Set.of("RequestMapping", "GetMapping", "PostMapping", "PutMapping",
            "DeleteMapping", "PatchMapping");

    /** While folding one URI (#137): the value to use for a branching local, when one is chosen; by identity. */
    private Map<VariableDeclarator, Expression> chosen = Map.of();
    /** While folding one URI (#137): the branching locals met with no value chosen, in the order met. */
    private final List<VariableDeclarator> branched = new ArrayList<>();

    private final List<Bean> beans = new ArrayList<>();
    /** {@code file:line} of each {@code RestTemplateCustomizer} bean of the module. */
    private final List<String> customizers = new ArrayList<>();
    /** Methods of the module by {@code name/arity}. */
    private final Map<String, List<MethodDeclaration>> methods = new HashMap<>();
    /** Request handlers in source order: name and {@code file:line} of the mapping annotation. */
    private final Map<MethodDeclaration, String[]> handlerNames = new java.util.IdentityHashMap<>();
    private final List<MethodDeclaration> handlerOrder = new ArrayList<>();
    /** The handlers that reach each method, filled after every unit is read. */
    private final Map<CallableDeclaration<?>, Map<String, String>> reachedBy = new java.util.IdentityHashMap<>();
    /** Startup callbacks in source order (#54): name and {@code file:line} of what makes each one. */
    private final Map<MethodDeclaration, String[]> startupNames = new java.util.IdentityHashMap<>();
    private final List<MethodDeclaration> startupOrder = new ArrayList<>();
    /** The startup callbacks that reach each method (#54). */
    private final Map<CallableDeclaration<?>, Map<String, String>> startedBy = new java.util.IdentityHashMap<>();
    /** Handlers whose search went past {@link #MAX_DEPTH}: they reach every method. */
    private final Map<String, String> everywhere = new java.util.TreeMap<>();
    private Unit unit;

    private ClientCallScanner() {}

    /** Every {@code .java} file under {@code sourceDir}; file names in evidence are relative to {@code root}. */
    public static List<ClientCall> scan(Path root, Path sourceDir) {
        if (!Files.isDirectory(sourceDir)) {
            return List.of();
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(sourceDir)) {
            files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        } catch (IOException e) {
            throw new InvalidSpecException(sourceDir + ": cannot list sources: " + e.getMessage(), e);
        }
        Map<String, String> sources = new LinkedHashMap<>();
        for (Path file : files) {
            String name = root.relativize(file).toString().replace('\\', '/');
            try {
                sources.put(name, Files.readString(file, StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new InvalidSpecException(name + ": cannot read: " + e.getMessage(), e);
            }
        }
        return parse(sources);
    }

    /** @param sources Java source per file name, in the order to scan them */
    public static List<ClientCall> parse(Map<String, String> sources) {
        List<Unit> units = new ArrayList<>();
        sources.forEach((file, source) -> {
            ParseResult<CompilationUnit> result = PARSER.parse(source);
            CompilationUnit cu = result.getResult().filter(r -> result.isSuccessful()).orElseThrow(() ->
                    new InvalidSpecException(file + ": cannot parse Java: " + result.getProblems().get(0).getMessage()));
            units.add(new Unit(cu, file));
        });
        ClientCallScanner s = new ClientCallScanner();
        for (Unit u : units) {
            s.unit = u;
            s.collectBeans();
            s.collectMethods();
        }
        s.reach();
        List<ClientCall> calls = new ArrayList<>();
        for (Unit u : units) {
            s.unit = u;
            s.collectCalls(calls);
        }
        calls.sort(Comparator.comparing((ClientCall c) -> c.evidence().substring(0, c.evidence().lastIndexOf(':')))
                .thenComparingInt(c -> lineOf(c.evidence())));
        return calls;
    }

    // ---- beans -----------------------------------------------------------

    private void collectBeans() {
        for (MethodDeclaration m : unit.cu().findAll(MethodDeclaration.class)) {
            if (!hasAnnotation(m.getAnnotations(), "org.springframework.context.annotation.Bean")) {
                continue;
            }
            String at = unit.file() + ":" + line(m.getName());
            if (simpleName(m.getType().asString()).equals("RestTemplateCustomizer")) {
                customizers.add(at);
            }
            String type = canonical(m.getType());
            if (type != null) {
                beans.add(new Bean(type, hasAnnotation(m.getAnnotations(), LOAD_BALANCED), at,
                        type.equals("RestTemplate") ? construction(m, at) : null));
            }
        }
    }

    /** #136: what the body of a RestTemplate {@code @Bean} method returns. */
    private Construction construction(MethodDeclaration m, String at) {
        List<ReturnStmt> returns = m.findAll(ReturnStmt.class);
        if (returns.size() != 1 || returns.get(0).getExpression().isEmpty()) {
            return Construction.other("@Bean " + m.getNameAsString() + " at " + at + " is not a single return");
        }
        Expression e = returns.get(0).getExpression().get();
        String where = unit.file() + ":" + line(e);
        if (e instanceof ObjectCreationExpr o && simpleName(o.getType().getNameAsString()).equals("RestTemplate")) {
            return o.getArguments().isEmpty()
                    ? new Construction(Construction.Kind.NEW, null, null, "new RestTemplate() at " + where)
                    : Construction.other(o + " at " + where + " is given its own request factory");
        }
        if (!(e instanceof MethodCallExpr build) || !build.getNameAsString().equals("build")
                || !build.getArguments().isEmpty()) {
            return Construction.other(e + " at " + where + " is not new RestTemplate() or a builder's build()");
        }
        Duration connect = null;
        Duration read = null;
        Expression scope = build.getScope().orElse(null);
        while (scope instanceof MethodCallExpr call) {
            String name = call.getNameAsString();
            if (FACTORY_CALLS.contains(name)) {
                return Construction.other(e + " at " + where + ": " + name + "(...) sets or customizes the request "
                        + "factory");
            }
            boolean isConnect = name.equals("connectTimeout") || name.equals("setConnectTimeout");
            boolean isRead = name.equals("readTimeout") || name.equals("setReadTimeout");
            if (isConnect || isRead) {
                Duration d = call.getArguments().size() == 1 ? duration(call.getArgument(0)) : null;
                if (d == null) {
                    return Construction.other(e + " at " + where + ": " + call + " is not a literal Duration");
                }
                // the call nearest build() wins, as it is the last one applied
                if (isConnect && connect == null) {
                    connect = d;
                }
                if (isRead && read == null) {
                    read = d;
                }
            }
            scope = call.getScope().orElse(null);
        }
        boolean fromBuilder = scope instanceof ObjectCreationExpr o
                && simpleName(o.getType().getNameAsString()).equals("RestTemplateBuilder") && o.getArguments().isEmpty()
                || scope instanceof NameExpr n && m.getParameters().stream().anyMatch(p ->
                        p.getNameAsString().equals(n.getNameAsString())
                                && simpleName(p.getType().asString()).equals("RestTemplateBuilder"));
        return fromBuilder
                ? new Construction(Construction.Kind.BUILDER, connect, read, e + " at " + where)
                : Construction.other(e + " at " + where + " is not built from a RestTemplateBuilder");
    }

    /** {@code Duration.ofMillis(n)}, {@code ofSeconds(n)} or {@code ofMinutes(n)} with a literal {@code n}. */
    private static Duration duration(Expression e) {
        if (!(e instanceof MethodCallExpr m) || m.getArguments().size() != 1 || m.getScope().isEmpty()
                || !simpleName(m.getScope().get().toString()).equals("Duration")
                || !(m.getArgument(0) instanceof com.github.javaparser.ast.expr.LiteralStringValueExpr n)
                || !(n instanceof com.github.javaparser.ast.expr.IntegerLiteralExpr
                        || n instanceof com.github.javaparser.ast.expr.LongLiteralExpr)) {
            return null;
        }
        long v;
        try {
            v = Long.parseLong(n.getValue().replace("_", "").replaceAll("[lL]$", ""));
        } catch (NumberFormatException x) {
            return null;
        }
        return switch (m.getNameAsString()) {
            case "ofMillis" -> Duration.ofMillis(v);
            case "ofSeconds" -> Duration.ofSeconds(v);
            case "ofMinutes" -> Duration.ofMinutes(v);
            default -> null;
        };
    }

    /** #136: how the RestTemplate bean a call is injected with is built; null when it is not such a bean. */
    private Construction built(Trace t) {
        if (t.origin() != Origin.INJECTED || !"RestTemplate".equals(t.type())) {
            return null;
        }
        List<Bean> lb = beans.stream().filter(b -> b.type().equals("RestTemplate") && b.loadBalanced()).toList();
        if (lb.isEmpty()) {
            return null;
        }
        // beans built the same way give the same timeouts, wherever they are
        long ways = lb.stream().map(b -> java.util.Arrays.asList(b.built().kind(), b.built().connect(),
                b.built().read())).distinct().count();
        if (ways > 1) {
            return Construction.other("the module has " + lb.size() + " @LoadBalanced RestTemplate beans ("
                    + String.join(", ", lb.stream().map(Bean::evidence).toList()) + "), built differently");
        }
        Construction c = lb.get(0).built();
        if (c.kind() == Construction.Kind.BUILDER && !customizers.isEmpty()) {
            return Construction.other(c.evidence() + "; RestTemplateCustomizer beans at "
                    + String.join(", ", customizers) + " may change its request factory");
        }
        return c;
    }

    // ---- request handlers (ADR 0022) ---------------------------------------

    private void collectMethods() {
        for (MethodDeclaration m : unit.cu().findAll(MethodDeclaration.class)) {
            methods.computeIfAbsent(m.getNameAsString() + "/" + m.getParameters().size(), k -> new ArrayList<>())
                    .add(m);
            startupTrigger(m).ifPresent(at -> {
                String owner = m.findAncestor(TypeDeclaration.class).map(t -> t.getNameAsString()).orElse("?");
                startupNames.put(m, new String[] {owner + "#" + m.getNameAsString(), at});
                startupOrder.add(m);
            });
            Optional<TypeDeclaration> declaring = m.findAncestor(TypeDeclaration.class);
            boolean feign = declaring.isPresent() && ((TypeDeclaration<?>) declaring.get()).getAnnotations().stream()
                    .anyMatch(x -> simpleName(x.getNameAsString()).equals("FeignClient"));
            for (AnnotationExpr a : feign ? new NodeList<AnnotationExpr>() : m.getAnnotations()) {
                String simple = simpleName(a.getNameAsString());
                if (MAPPINGS.contains(simple) && hasAnnotation(NodeList.nodeList(a), MAPPING + simple)) {
                    String owner = m.findAncestor(TypeDeclaration.class).map(t -> t.getNameAsString()).orElse("?");
                    handlerNames.put(m, new String[] {owner + "#" + m.getNameAsString(),
                            unit.file() + ":" + line(a)});
                    handlerOrder.add(m);
                    break;
                }
            }
        }
    }

    /** From each handler and startup callback, every method its calls may reach. */
    private void reach() {
        for (MethodDeclaration h : handlerOrder) {
            String[] name = handlerNames.get(h);
            // A mapping on an interface method without a body is served by its implementations.
            List<MethodDeclaration> from = h.getBody().isPresent() ? List.of(h)
                    : methods.getOrDefault(h.getNameAsString() + "/" + h.getParameters().size(), List.of());
            Map<CallableDeclaration<?>, Boolean> seen = new java.util.IdentityHashMap<>();
            seen.put(h, true);
            if (!reachable(from, seen)) {
                everywhere.put(name[0], name[1]);
            }
            for (CallableDeclaration<?> m : seen.keySet()) {
                reachedBy.computeIfAbsent(m, k -> new java.util.TreeMap<>()).put(name[0], name[1]);
            }
        }
        for (MethodDeclaration st : startupOrder) {
            String[] name = startupNames.get(st);
            Map<CallableDeclaration<?>, Boolean> seen = new java.util.IdentityHashMap<>();
            reachable(List.of(st), seen);       // past the depth limit, only what was seen is marked
            for (CallableDeclaration<?> m : seen.keySet()) {
                startedBy.computeIfAbsent(m, k -> new java.util.TreeMap<>()).put(name[0], name[1]);
            }
        }
    }

    /**
     * Adds to {@code seen} the methods reachable from {@code from} through calls matched by name and number of
     * arguments.
     *
     * @return false when the search stopped at {@link #MAX_DEPTH}
     */
    private boolean reachable(List<MethodDeclaration> from, Map<CallableDeclaration<?>, Boolean> seen) {
        List<MethodDeclaration> frontier = from;
        frontier.forEach(m -> seen.put(m, true));
        int depth = 0;
        while (!frontier.isEmpty()) {
            if (depth++ == MAX_DEPTH) {
                return false;
            }
            List<MethodDeclaration> next = new ArrayList<>();
            for (MethodDeclaration m : frontier) {
                for (MethodCallExpr call : m.findAll(MethodCallExpr.class)) {
                    for (MethodDeclaration target : methods.getOrDefault(
                            call.getNameAsString() + "/" + call.getArguments().size(), List.of())) {
                        if (seen.put(target, true) == null) {
                            next.add(target);
                        }
                    }
                }
            }
            frontier = next;
        }
        return true;
    }

    /** {@code file:line} of what makes {@code m} a startup callback (#54), with its kind, if it is one. */
    private Optional<String> startupTrigger(MethodDeclaration m) {
        for (AnnotationExpr a : m.getAnnotations()) {
            String simple = simpleName(a.getNameAsString());
            if (simple.equals("PostConstruct")) {
                return Optional.of(unit.file() + ":" + line(a) + " (@PostConstruct)");
            }
            if (simple.equals("EventListener")) {
                List<String> events = new ArrayList<>();
                a.findAll(com.github.javaparser.ast.expr.ClassExpr.class)
                        .forEach(c -> events.add(simpleName(c.getType().asString())));
                if (events.isEmpty() && m.getParameters().size() == 1) {
                    events.add(simpleName(m.getParameter(0).getType().asString()));
                }
                if (!events.isEmpty() && events.stream().allMatch(ClientCallScanner::applicationEvent)) {
                    return Optional.of(unit.file() + ":" + line(a) + " (@EventListener on "
                            + String.join(", ", events) + ")");
                }
            }
            if (simple.equals("Bean") && Set.of("ApplicationRunner", "CommandLineRunner")
                    .contains(simpleName(m.getType().asString()))) {
                return Optional.of(unit.file() + ":" + line(a) + " (@Bean " + simpleName(m.getType().asString())
                        + ")");
            }
        }
        Optional<TypeDeclaration> declaring = m.findAncestor(TypeDeclaration.class);
        if (declaring.isEmpty() || !(declaring.get()
                instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration c)) {
            return Optional.empty();
        }
        String at = unit.file() + ":" + line(m.getName());
        String name = m.getNameAsString();
        int arity = m.getParameters().size();
        for (ClassOrInterfaceType t : c.getImplementedTypes()) {
            String simple = simpleName(t.getNameAsString());
            if (Set.of("ApplicationRunner", "CommandLineRunner").contains(simple) && name.equals("run")
                    && arity == 1) {
                return Optional.of(at + " (" + simple + "#run)");
            }
            if (simple.equals("SmartInitializingSingleton") && name.equals("afterSingletonsInstantiated")
                    && arity == 0) {
                return Optional.of(at + " (SmartInitializingSingleton#afterSingletonsInstantiated)");
            }
            if (simple.equals("ApplicationListener") && name.equals("onApplicationEvent") && arity == 1
                    && t.getTypeArguments().filter(args -> args.size() == 1
                            && applicationEvent(simpleName(args.get(0).asString()))).isPresent()) {
                return Optional.of(at + " (ApplicationListener<"
                        + simpleName(t.getTypeArguments().get().get(0).asString()) + ">)");
            }
        }
        return Optional.empty();
    }

    /** {@code ApplicationStartedEvent}, {@code ApplicationReadyEvent}, ...: Spring Boot's lifecycle events. */
    private static boolean applicationEvent(String simple) {
        return simple.startsWith("Application") && simple.endsWith("Event")
                && simple.length() > "ApplicationEvent".length();
    }

    private Map<String, String> startup(CallableDeclaration<?> callable) {
        return startedBy.getOrDefault(callable, Map.of());
    }

    private Map<String, String> handlers(CallableDeclaration<?> callable) {
        Map<String, String> out = new java.util.TreeMap<>(reachedBy.getOrDefault(callable, Map.of()));
        out.putAll(everywhere);
        return out;
    }

    // ---- requests --------------------------------------------------------

    private void collectCalls(List<ClientCall> out) {
        for (MethodCallExpr call : unit.cu().findAll(MethodCallExpr.class)) {
            Optional<CallableDeclaration> callable = call.findAncestor(CallableDeclaration.class);
            Optional<TypeDeclaration> type = call.findAncestor(TypeDeclaration.class);
            if (callable.isEmpty() || type.isEmpty() || call.getScope().isEmpty()) {
                continue;
            }
            fluentRequest(call, callable.get(), type.get()).or(() -> templateRequest(call, callable.get(), type.get()))
                    .ifPresent(out::addAll);
        }
    }

    /** {@code <receiver>.get().uri(...)} or {@code <receiver>.method(HttpMethod.X).uri(...)}; {@code call} is the {@code uri}. */
    private Optional<List<ClientCall>> fluentRequest(MethodCallExpr call, CallableDeclaration<?> callable,
            TypeDeclaration<?> type) {
        if (!call.getNameAsString().equals("uri") || call.getArguments().isEmpty()
                || !(call.getScope().get() instanceof MethodCallExpr verb) || verb.getScope().isEmpty()) {
            return Optional.empty();
        }
        String name = verb.getNameAsString();
        String evidence = unit.file() + ":" + line(verb.getName());
        Val<String> method;
        if (verb.getArguments().isEmpty() && name.equals(name.toLowerCase(Locale.ROOT))
                && HttpMethods.METHODS.contains(name.toUpperCase(Locale.ROOT))) {
            method = Val.explicit(name.toUpperCase(Locale.ROOT), evidence);
        } else if (name.equals("method") && verb.getArguments().size() == 1) {
            method = methodArgument(verb.getArgument(0), evidence);
        } else {
            return Optional.empty();
        }
        Trace trace = trace(verb.getScope().get(), callable, type, 0);
        String client = trace.type() == null ? null : trace.type().replace(".Builder", "");
        if (client != null && !FLUENT_CLIENTS.contains(client)) {
            return Optional.empty();
        }
        return Optional.of(request(callable, type, client, trace, method, call.getArgument(0), evidence));
    }

    /** {@code restTemplate.getForObject(url, ...)}, {@code restTemplate.exchange(url, HttpMethod.X, ...)}, ... */
    private Optional<List<ClientCall>> templateRequest(MethodCallExpr call, CallableDeclaration<?> callable,
            TypeDeclaration<?> type) {
        String verb = TEMPLATE_METHODS.get(call.getNameAsString());
        if (verb == null || call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Trace trace = trace(call.getScope().get(), callable, type, 0);
        if (!"RestTemplate".equals(trace.type())) {
            return Optional.empty();
        }
        String evidence = unit.file() + ":" + line(call.getName());
        Val<String> method;
        if (!verb.isEmpty()) {
            method = Val.explicit(verb, evidence + " (RestTemplate#" + call.getNameAsString() + ")");
        } else if (call.getArguments().size() >= 2) {
            method = methodArgument(call.getArgument(1), evidence);
        } else {
            method = Val.unknown(evidence + ": HTTP method is in a RequestEntity, not read");
        }
        return Optional.of(request(callable, type, "RestTemplate", trace, method, call.getArgument(0), evidence));
    }

    /** One request, or one per value of the local its URI branches on (#137). */
    private List<ClientCall> request(CallableDeclaration<?> callable, TypeDeclaration<?> type, String client,
            Trace trace, Val<String> method, Expression uriArg, String evidence) {
        String typeName = type.getFullyQualifiedName().orElse(type.getNameAsString());
        String methodName = callable instanceof ConstructorDeclaration ? "<init>" : callable.getNameAsString();
        String qualified = typeName + "#" + methodName;
        Val<Boolean> loadBalanced = loadBalanced(trace);
        List<String> resilience4j = resilience4j(callable, type);
        Map<String, String> handlers = handlers(callable);
        Construction built = built(trace);
        Map<String, String> startup = startup(callable);

        chosen = Map.of();
        branched.clear();
        Target single = target(uriArg, callable, type, evidence, null);
        if (branched.isEmpty()) {
            return List.of(new ClientCall(qualified, client, loadBalanced, method, single.host(), single.path(),
                    uriArg.toString(), resilience4j, evidence, handlers, built, null, startup));
        }
        VariableDeclarator local = branched.get(0);
        List<Expression> values = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        String why = branches(local, callable, values, labels);
        List<ClientCall> out = new ArrayList<>();
        for (int i = 0; why == null && i < values.size(); i++) {
            chosen = new java.util.IdentityHashMap<>(Map.of());
            chosen.put(local, values.get(i));
            branched.clear();
            Target t = target(uriArg, callable, type, evidence, local.getNameAsString() + " = " + values.get(i)
                    + " at " + labels.get(i).substring(labels.get(i).indexOf(" at ") + 4));
            if (!branched.isEmpty()) {
                why = "the value at " + labels.get(i) + " depends on " + branched.get(0).getNameAsString()
                        + ", also assigned in several places";
            } else if (!t.host().isKnown()) {
                why = "the value at " + labels.get(i) + " has no host";
            } else {
                out.add(new ClientCall(qualified, client, loadBalanced, method, t.host(), t.path(),
                        uriArg.toString(), resilience4j, evidence, handlers, built, labels.get(i), startup));
            }
        }
        chosen = Map.of();
        branched.clear();
        if (why != null) {
            Val<String> host = Val.unknown(evidence + ": host not resolved from " + uriArg + "; "
                    + local.getNameAsString() + " is assigned at " + String.join(", ", labels) + " and " + why);
            return List.of(new ClientCall(qualified, client, loadBalanced, method, host, single.path(),
                    uriArg.toString(), resilience4j, evidence, handlers, built, null, startup));
        }
        return out;
    }

    /** A request's host and path. */
    private record Target(Val<String> host, String path) {}

    /** @param branch the value chosen for the local the URI branches on, for the evidence; null when none */
    private Target target(Expression uriArg, CallableDeclaration<?> callable, TypeDeclaration<?> type,
            String evidence, String branch) {
        List<String> caveats = new ArrayList<>();
        if (branch != null) {
            caveats.add(branch);
        }
        List<Part> parts = fold(uriArg, callable, type, caveats, 0);
        StringBuilder leading = new StringBuilder();
        int literals = 0;
        while (literals < parts.size() && parts.get(literals).literal()) {
            leading.append(parts.get(literals++).text());
        }
        Val<String> host = Val.unknown(evidence + ": host not resolved from " + uriArg);
        String path = render(parts);
        Matcher m = URL.matcher(leading);
        if (m.matches() && (m.group(2) != null || literals == parts.size())) {
            String rest = (m.group(2) == null ? "" : m.group(2)) + render(parts.subList(literals, parts.size()));
            String where = evidence + ": " + uriArg + (caveats.isEmpty() ? "" : " (" + String.join("; ", caveats) + ")");
            host = Val.explicit(m.group(1), where);
            path = path(rest);
        }
        return new Target(host, path);
    }

    /**
     * The values of a local assigned in its method (#137): its initializer, unless absent, {@code ""} or
     * {@code null}, then each assignment in source order, with labels such as
     * {@code requestUrl at RebookServiceImpl.java:297}.
     *
     * @return null when every value is a plain assignment, else why the values are not enumerated
     */
    private String branches(VariableDeclarator local, CallableDeclaration<?> callable, List<Expression> values,
            List<String> labels) {
        String name = local.getNameAsString();
        String file = Path.of(unit.file()).getFileName().toString();
        String why = null;
        local.getInitializer().filter(init -> !init.isNullLiteralExpr()
                        && !(init instanceof StringLiteralExpr s && s.asString().isEmpty()))
                .ifPresent(init -> {
                    values.add(init);
                    labels.add(name + " at " + file + ":" + line(local.getName()));
                });
        for (AssignExpr a : localAssignments(name, callable)) {
            labels.add(name + " at " + file + ":" + line(a));
            values.add(a.getValue());
            if (a.getOperator() != AssignExpr.Operator.ASSIGN) {
                why = "the one at " + file + ":" + line(a) + " is a compound assignment (" + a.getOperator().asString()
                        + ")";
            }
        }
        return why;
    }

    // ---- clients ---------------------------------------------------------

    private Val<Boolean> loadBalanced(Trace t) {
        return switch (t.origin()) {
            case LOCAL -> Val.explicit(false, t.evidence() + ": built in place, without a load balancer");
            case UNTRACED -> Val.unknown(t.evidence());
            case INJECTED -> {
                if (t.loadBalancedAnnotation()) {
                    yield Val.explicit(true, t.evidence() + ": injection point is @LoadBalanced");
                }
                List<Bean> ofType = beans.stream().filter(b -> b.type().equals(t.type())).toList();
                List<String> lb = ofType.stream().filter(Bean::loadBalanced).map(Bean::evidence).toList();
                List<String> plain = ofType.stream().filter(b -> !b.loadBalanced()).map(Bean::evidence).toList();
                if (lb.isEmpty()) {
                    yield Val.explicit(false, t.evidence() + ": no @LoadBalanced " + t.type() + " bean in the module");
                }
                if (!plain.isEmpty()) {
                    yield Val.unknown(t.evidence() + ": the module has @LoadBalanced " + t.type() + " beans ("
                            + String.join(", ", lb) + ") and others (" + String.join(", ", plain)
                            + "); which one is injected depends on qualifiers, not read");
                }
                yield Val.explicit(true, "@LoadBalanced " + t.type() + " bean at " + String.join(", ", lb)
                        + ", injected at " + t.evidence());
            }
        };
    }

    /** Where the client value {@code e}, seen in {@code callable}, comes from. */
    private Trace trace(Expression e, CallableDeclaration<?> callable, TypeDeclaration<?> type, int depth) {
        String where = unit.file() + ":" + line(e);
        if (depth > MAX_DEPTH) {
            return Trace.untraced(null, where + ": client not traced (too deep)");
        }
        if (e instanceof EnclosedExpr en) {
            return trace(en.getInner(), callable, type, depth + 1);
        }
        if (e instanceof MethodCallExpr m) {
            if (m.getScope().isPresent() && m.getScope().get() instanceof NameExpr n
                    && FLUENT_CLIENTS.contains(n.getNameAsString())
                    && (m.getNameAsString().equals("builder") || m.getNameAsString().equals("create"))) {
                return new Trace(n.getNameAsString(), Origin.LOCAL, false, where + " (" + m + ")");
            }
            if (m.getScope().isPresent()) {
                return trace(m.getScope().get(), callable, type, depth + 1);    // builder steps keep the client
            }
            return Trace.untraced(null, where + ": client returned by " + m + ", not traced");
        }
        if (e instanceof ObjectCreationExpr o) {
            String created = canonical(o.getType());
            return created != null
                    ? new Trace(created, Origin.LOCAL, false, where + " (" + o + ")")
                    : Trace.untraced(null, where + ": " + o + " is not a known client type");
        }
        Optional<String> name = variableName(e);
        if (name.isEmpty()) {
            return Trace.untraced(null, where + ": client " + e + " not traced");
        }
        return variable(name.get(), e instanceof NameExpr, callable, type, depth, where);
    }

    private Trace variable(String name, boolean bare, CallableDeclaration<?> callable, TypeDeclaration<?> type,
            int depth, String where) {
        if (bare) {
            Optional<VariableDeclarator> local = local(name, callable);
            if (local.isPresent()) {
                VariableDeclarator v = local.get();
                return v.getInitializer().map(init -> trace(init, callable, type, depth + 1))
                        .orElseGet(() -> Trace.untraced(canonical(v.getType()), where + ": local " + name
                                + " without initializer, not traced"));
            }
            for (Parameter p : callable.getParameters()) {
                if (p.getNameAsString().equals(name)) {
                    String pType = canonical(p.getType());
                    String at = unit.file() + ":" + line(p.getName());
                    if (callable instanceof ConstructorDeclaration
                            || hasAnnotation(callable.getAnnotations(), "org.springframework.context.annotation.Bean")) {
                        return new Trace(pType, Origin.INJECTED, hasAnnotation(p.getAnnotations(), LOAD_BALANCED),
                                "parameter " + name + " at " + at);
                    }
                    return Trace.untraced(pType, at + ": client is the parameter " + name + ", passed by callers");
                }
            }
        }
        for (FieldDeclaration f : type.getFields()) {
            for (VariableDeclarator v : f.getVariables()) {
                if (!v.getNameAsString().equals(name)) {
                    continue;
                }
                String fType = canonical(v.getType());
                String at = unit.file() + ":" + line(v.getName());
                List<Expression> values = new ArrayList<>();
                v.getInitializer().ifPresent(values::add);
                List<AssignExpr> assigns = assignments(name, type);
                assigns.forEach(a -> values.add(a.getValue()));
                if (hasAnnotation(f.getAnnotations(), LOAD_BALANCED)) {
                    return new Trace(fType, Origin.INJECTED, true, "field " + name + " at " + at);
                }
                if (values.isEmpty()) {
                    return new Trace(fType, Origin.INJECTED, false, "field " + name + " at " + at
                            + " (not assigned in the class)");
                }
                if (values.size() > 1) {
                    return Trace.untraced(fType, at + ": field " + name + " is assigned " + values.size()
                            + " times, not traced");
                }
                CallableDeclaration<?> in = assigns.isEmpty() ? callable
                        : assigns.get(0).findAncestor(CallableDeclaration.class).orElse(callable);
                Trace t = trace(values.get(0), in, type, depth + 1);
                return t.type() == null ? new Trace(fType, t.origin(), t.loadBalancedAnnotation(), t.evidence()) : t;
            }
        }
        return Trace.untraced(null, where + ": client " + name + " not traced");
    }

    // ---- URIs ------------------------------------------------------------

    private List<Part> fold(Expression e, CallableDeclaration<?> callable, TypeDeclaration<?> type,
            List<String> caveats, int depth) {
        return fold(e, callable, type, caveats, depth, null);
    }

    /**
     * @param bound inside a helper method (#55): its parameters, folded at the call; null outside one, where a call
     *              to a helper may be folded
     */
    private List<Part> fold(Expression e, CallableDeclaration<?> callable, TypeDeclaration<?> type,
            List<String> caveats, int depth, Map<String, List<Part>> bound) {
        if (depth > MAX_DEPTH) {
            return List.of(new Part("{?}", false));
        }
        if (e instanceof StringLiteralExpr s) {
            return List.of(new Part(s.asString(), true));
        }
        if (e instanceof TextBlockLiteralExpr t) {
            return List.of(new Part(t.asString(), true));
        }
        if (e instanceof EnclosedExpr en) {
            return fold(en.getInner(), callable, type, caveats, depth + 1, bound);
        }
        if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
            List<Part> out = new ArrayList<>(fold(b.getLeft(), callable, type, caveats, depth + 1, bound));
            out.addAll(fold(b.getRight(), callable, type, caveats, depth + 1, bound));
            return out;
        }
        if (e instanceof MethodCallExpr m && m.getNameAsString().equals("create") && m.getArguments().size() == 1
                && m.getScope().filter(s -> Set.of("URI", "java.net.URI").contains(s.toString())).isPresent()) {
            return fold(m.getArgument(0), callable, type, caveats, depth + 1, bound);
        }
        if (e instanceof MethodCallExpr m && bound == null) {
            Optional<List<Part>> helped = helper(m, callable, type, caveats, depth);
            if (helped.isPresent()) {
                return helped.get();
            }
        }
        Optional<String> name = variableName(e);
        if (name.isPresent()) {
            if (bound != null && e instanceof NameExpr && bound.containsKey(name.get())) {
                return bound.get(name.get());
            }
            Optional<VariableDeclarator> local = e instanceof NameExpr ? local(name.get(), callable) : Optional.empty();
            if (local.isPresent() && !localAssignments(name.get(), callable).isEmpty()) {
                Expression pick = chosen.get(local.get());
                if (pick != null) {
                    return fold(pick, callable, type, caveats, depth + 1, bound);
                }
                if (branched.stream().noneMatch(v -> v == local.get())) {
                    branched.add(local.get());
                }
                return List.of(new Part("{" + name.get() + "}", false));
            }
            if (local.isPresent() && local.get().getInitializer().isPresent()) {
                return fold(local.get().getInitializer().get(), callable, type, caveats, depth + 1, bound);
            }
            if (local.isEmpty()) {
                Optional<VariableDeclarator> field = type.getFields().stream().flatMap(f -> f.getVariables().stream())
                        .filter(v -> v.getNameAsString().equals(name.get())).findFirst();
                if (field.isPresent() && field.get().getInitializer().isPresent()) {
                    for (AssignExpr a : assignments(name.get(), type)) {
                        caveats.add("field " + name.get() + " is also assigned at " + unit.file() + ":" + line(a));
                    }
                    return fold(field.get().getInitializer().get(), callable, type, caveats, depth + 1, bound);
                }
            }
            return List.of(new Part("{" + name.get() + "}", false));
        }
        return List.of(new Part("{?}", false));
    }

    /**
     * A call to the only method of its class with that name and number of parameters, whose body is a single
     * {@code return <expr>}: the expression folded with the parameters bound to the call's arguments (#55). One
     * level only: a helper's own calls stay holes.
     */
    private Optional<List<Part>> helper(MethodCallExpr call, CallableDeclaration<?> callable, TypeDeclaration<?> type,
            List<String> caveats, int depth) {
        if (call.getScope().isPresent() && !call.getScope().get().isThisExpr()) {
            return Optional.empty();
        }
        List<MethodDeclaration> candidates = type.getMethodsByName(call.getNameAsString()).stream()
                .filter(md -> md.getParameters().size() == call.getArguments().size()).toList();
        if (candidates.size() != 1 || candidates.get(0).getBody().isEmpty()) {
            return Optional.empty();
        }
        MethodDeclaration helper = candidates.get(0);
        List<Statement> statements = helper.getBody().get().getStatements();
        if (statements.size() != 1 || !(statements.get(0) instanceof ReturnStmt ret) || ret.getExpression().isEmpty()) {
            return Optional.empty();
        }
        Map<String, List<Part>> bound = new HashMap<>();
        for (int i = 0; i < call.getArguments().size(); i++) {
            bound.put(helper.getParameter(i).getNameAsString(),
                    fold(call.getArgument(i), callable, type, caveats, depth + 1, null));
        }
        caveats.add(call + " folded from the return of " + helper.getNameAsString() + " at " + unit.file() + ":"
                + line(ret));
        return Optional.of(fold(ret.getExpression().get(), helper, type, caveats, depth + 1, bound));
    }

    private static String render(List<Part> parts) {
        StringBuilder b = new StringBuilder();
        parts.forEach(p -> b.append(p.text()));
        return b.toString();
    }

    /** {@code :8080/owners/{id}?x=1} → {@code /owners/{id}}. */
    private static String path(String rest) {
        String p = rest.replaceFirst("^:\\d+", "");
        int cut = p.length();
        for (char c : new char[] {'?', '#'}) {
            int i = p.indexOf(c);
            if (i >= 0 && i < cut) {
                cut = i;
            }
        }
        p = p.substring(0, cut);
        return p.startsWith("/") ? p : "/" + p;
    }

    // ---- helpers ---------------------------------------------------------

    /** {@code HttpMethod.POST} or a statically imported {@code POST}; anything else is not resolved. */
    private static Val<String> methodArgument(Expression arg, String evidence) {
        String name = null;
        if (arg instanceof FieldAccessExpr f && f.getScope().toString().endsWith("HttpMethod")) {
            name = f.getNameAsString();
        } else if (arg instanceof NameExpr n) {
            name = n.getNameAsString();
        }
        return name != null && HttpMethods.METHODS.contains(name)
                ? Val.explicit(name, evidence)
                : Val.unknown(evidence + ": HTTP method is not a constant: " + arg);
    }

    /** {@code name} or {@code this.name}. */
    private static Optional<String> variableName(Expression e) {
        if (e instanceof NameExpr n) {
            return Optional.of(n.getNameAsString());
        }
        if (e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr) {
            return Optional.of(f.getNameAsString());
        }
        return Optional.empty();
    }

    private static Optional<VariableDeclarator> local(String name, CallableDeclaration<?> callable) {
        return callable.findAll(VariableDeclarator.class).stream()
                .filter(v -> v.getNameAsString().equals(name))
                .filter(v -> v.findAncestor(FieldDeclaration.class).isEmpty())
                .findFirst();
    }

    /** Assignments {@code name = ...} (or {@code +=}, ...) to a local of {@code callable}, in source order. */
    private static List<AssignExpr> localAssignments(String name, CallableDeclaration<?> callable) {
        return callable.findAll(AssignExpr.class).stream()
                .filter(a -> a.getTarget() instanceof NameExpr n && n.getNameAsString().equals(name))
                .toList();
    }

    /** Assignments to the field {@code name} ({@code name = ...} or {@code this.name = ...}) anywhere in the type. */
    private static List<AssignExpr> assignments(String name, TypeDeclaration<?> type) {
        return type.findAll(AssignExpr.class).stream()
                .filter(a -> variableName(a.getTarget()).filter(name::equals).isPresent())
                .filter(a -> !(a.getTarget() instanceof NameExpr) || a.findAncestor(CallableDeclaration.class)
                        .map(c -> (CallableDeclaration<?>) c)
                        .map(c -> local(name, c).isEmpty() && c.getParameters().stream()
                                .noneMatch(p -> p.getNameAsString().equals(name)))
                        .orElse(true))
                .toList();
    }

    private List<String> resilience4j(CallableDeclaration<?> callable, TypeDeclaration<?> type) {
        List<String> out = new ArrayList<>();
        for (NodeList<AnnotationExpr> list : List.of(callable.getAnnotations(), type.getAnnotations())) {
            for (AnnotationExpr a : list) {
                if (R4J_ANNOTATIONS.contains(simpleName(a.getNameAsString())) && resolves(a, R4J)) {
                    out.add("@" + simpleName(a.getNameAsString()) + " at " + unit.file() + ":" + line(a));
                }
            }
        }
        return out;
    }

    private boolean hasAnnotation(NodeList<AnnotationExpr> annotations, String qualified) {
        return annotations.stream().anyMatch(a -> a.getNameAsString().equals(qualified)
                || a.getNameAsString().equals(simpleName(qualified)) && resolves(a, qualified));
    }

    /** Whether {@code a} names {@code qualified}: a type, or with a trailing {@code .} any type in that package tree. */
    private boolean resolves(AnnotationExpr a, String qualified) {
        boolean prefix = qualified.endsWith(".");
        String written = a.getNameAsString();
        if (written.contains(".")) {
            return prefix ? written.startsWith(qualified) : written.equals(qualified);
        }
        for (ImportDeclaration i : unit.cu().getImports()) {
            String imported = i.getNameAsString();
            if (i.isStatic()) {
                continue;
            }
            String type = i.isAsterisk() ? imported + "." + written : imported;
            if (type.endsWith("." + written) && (prefix ? type.startsWith(qualified) : type.equals(qualified))) {
                return true;
            }
        }
        return false;
    }

    /** One of {@link #CLIENT_TYPES}, or null: {@code WebClient.Builder}, an imported {@code Builder}, a qualified name. */
    private String canonical(Type t) {
        if (!(t instanceof ClassOrInterfaceType c)) {
            return null;
        }
        String written = c.getNameWithScope();
        String[] segments = written.split("\\.");
        int first = 0;
        while (first < segments.length - 1 && !Character.isUpperCase(segments[first].charAt(0))) {
            first++;
        }
        String name = String.join(".", List.of(segments).subList(first, segments.length));
        if (name.equals("Builder")) {
            for (ImportDeclaration i : unit.cu().getImports()) {
                String imported = i.getNameAsString();
                for (String client : FLUENT_CLIENTS) {
                    if (!i.isStatic() && !i.isAsterisk() && imported.endsWith("." + client + ".Builder")) {
                        name = client + ".Builder";
                    }
                }
            }
        }
        return CLIENT_TYPES.contains(name) ? name : null;
    }

    private static String simpleName(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static int lineOf(String evidence) {
        return Integer.parseInt(evidence.substring(evidence.lastIndexOf(':') + 1));
    }

    private static int line(Node n) {
        return n.getBegin().map(p -> p.line).orElse(0);
    }
}
