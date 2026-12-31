package io.github.hasanyelaldi.plimsoll.collect;

import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.BreakerCallScanner;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.CustomizerScanner;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.CustomizerScanner.Customizations;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.SpringCloudCircuitBreakers;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.WrappedCalls;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.CustomizerScanner.Factory;
import io.github.hasanyelaldi.plimsoll.collect.detect.Detector;
import io.github.hasanyelaldi.plimsoll.collect.effective.EffectiveDiff;
import io.github.hasanyelaldi.plimsoll.collect.effective.EffectiveDumps;
import io.github.hasanyelaldi.plimsoll.collect.effective.EffectiveDumps.Effective;
import io.github.hasanyelaldi.plimsoll.collect.gateway.GatewayCollector;
import io.github.hasanyelaldi.plimsoll.collect.http.ClientCallScanner;
import io.github.hasanyelaldi.plimsoll.collect.http.HttpClientCollector;
import io.github.hasanyelaldi.plimsoll.collect.http.HttpClientCollector.EdgeKey;
import io.github.hasanyelaldi.plimsoll.collect.istio.DataPlane;
import io.github.hasanyelaldi.plimsoll.collect.istio.DeploymentVariants;
import io.github.hasanyelaldi.plimsoll.collect.istio.IstioCollector;
import io.github.hasanyelaldi.plimsoll.collect.istio.IstioCollector.Kind;
import io.github.hasanyelaldi.plimsoll.collect.istio.IstioCollector.Route;
import io.github.hasanyelaldi.plimsoll.collect.kb.DefaultsKb;
import io.github.hasanyelaldi.plimsoll.collect.kb.DefaultsKb.OtherVersion;
import io.github.hasanyelaldi.plimsoll.collect.maven.LibraryVersions;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.Resilience4jCollector;
import io.github.hasanyelaldi.plimsoll.collect.spring.RequestMappingScanner;
import io.github.hasanyelaldi.plimsoll.collect.spring.RequestMappingScanner.Mapping;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties.Property;
import io.github.hasanyelaldi.plimsoll.collect.springai.SpringAiCollector;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.model.ConfigDifference;
import io.github.hasanyelaldi.plimsoll.model.Detection;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import io.github.hasanyelaldi.plimsoll.model.UnreadSource;
import io.github.hasanyelaldi.plimsoll.model.Val;
import io.github.hasanyelaldi.plimsoll.report.Coverage;
import io.github.hasanyelaldi.plimsoll.report.Coverage.EdgeSearch;
import io.github.hasanyelaldi.plimsoll.report.Coverage.ServiceSources;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Collects the service graph of a directory: finds its service modules and Istio manifests, runs every collector
 * on them and assembles edges ({@link GraphAssembler}) and services ({@link ServiceAssembler}).
 *
 * <ul>
 *   <li>A <b>service module</b> is a directory with an {@code edges-hint.yaml}, one of the
 *       {@link SpringProperties#SERVICE_CONFIG_FILES}, or a {@code src/main/java} directory whose code starts a
 *       Spring Boot application; a directory with only code and none of these (a library, a tool) is a note (#50). Its name is the hint's {@code service}, else
 *       {@code spring.application.name}, else the directory name. A hint and an application name that disagree, or
 *       two modules with one name, are invalid input.
 *   <li>Every module's request mappings are scanned, so that gateway routes reach the operations of their callees.
 *       A module with a hint gets the Resilience4j and HTTP client collectors; a module that configures gateway
 *       routes or default filters gets the Spring Cloud Gateway collector. Every module's code is also searched
 *       for load-balanced HTTP requests to the other services ({@link HttpClientCollector#discover}); the hint wins
 *       for the methods it names.
 *   <li>An <b>Istio manifest</b> is a {@code .yaml} / {@code .yml} file outside the modules' {@code src} directories
 *       that mentions {@code networking.istio.io/}, {@code install.istio.io/} (an IstioOperator) or
 *       {@code defaultHttpRetryPolicy} (an {@code istio} ConfigMap or Helm values with a MeshConfig, ADR 0016). Other
 *       YAML (Helm templates, Compose files) is not parsed for Istio policy. Without such a file the graph has no
 *       mesh, unless a Kubernetes manifest has data plane labels.
 *   <li>A file with a Gateway API {@code HTTPRoute} is read when the directory has an Istio manifest or data plane
 *       labels (ADR 0018). Otherwise its mesh routes are noted: other meshes implement HTTPRoute too.
 *   <li>When a Kubernetes manifest (a YAML file with {@code apiVersion:} and {@code kind:}) has Istio data plane
 *       labels ({@link DataPlane#MARKERS}), every Kubernetes manifest is read for namespaces, workloads and
 *       Services, and the data plane mode decides which edges get an Istio layer (ADR 0017).
 *   <li>Without data plane labels, the directories of workload manifests are deployment variants (ADR 0024); a
 *       {@code .yaml.sample} / {@code .yml.sample} Kubernetes file counts as a workload manifest for them only.
 * </ul>
 *
 * <p>Every module is also searched for mechanisms no collector models ({@link Detector}), and so are
 * Kubernetes manifests, NGINX and Kong configuration anywhere in the directory (#42); they become PLM-C1. Its
 * configuration that was not read (profiles, imports, other config files) is listed in {@link Result#unreadSources()}.
 * {@link Result#coverage()} also says, per service, which files were read and, per edge, which layer kinds were
 * searched for: Resilience4j and the HTTP client on edges from an edges hint, the HTTP client on edges found in
 * code, Spring Cloud Gateway on gateway routes, and Istio on every edge when the directory has Istio manifests.
 *
 * <p>File names in evidence and notes are relative to the directory; a module's notes start with its service name.
 * Hidden directories, {@code target}, {@code build} and {@code node_modules} are skipped. Modules and manifests
 * are visited in path order and the notes are sorted, so the same directory always gives the same result.
 */
public final class ProjectCollector {

    public static final String EDGES_HINT = "edges-hint.yaml";
    private static final Set<String> SKIPPED = Set.of("target", "build", "node_modules");
    private static final List<String> ISTIO_MARKERS =
            List.of("networking.istio.io/", "install.istio.io/", "defaultHttpRetryPolicy");
    private static final Pattern HTTP_ROUTE = Pattern.compile("kind:\\s*[\"']?(HTTPRoute|GRPCRoute)");
    /** The PLM-C1 mechanism of kb/detectors/mechanisms.yaml the Spring AI collector models. */
    private static final String SPRING_AI_MECHANISM = "Spring AI retry";
    private static final List<String> BUILD_FILES = List.of("pom.xml", "build.gradle", "build.gradle.kts");
    private static final Comparator<EdgeSearch> EDGE_ORDER = Comparator.comparing(EdgeSearch::edge)
            .thenComparing(EdgeSearch::operation, Comparator.nullsFirst(Comparator.naturalOrder()));

    /**
     * @param notes every collector's and assembler's notes; sorted, without repeats
     * @param detections mechanisms found in the modules that no collector models; sorted, without repeats
     * @param coverage what was read per service and searched for per edge, and what was not read; each list sorted
     * @param differences settings whose value in a dump of the running service differs from the declared one
     *                    (ADR 0016); sorted
     */
    public record Result(ServiceGraph graph, List<String> notes, List<Detection> detections, Coverage coverage,
            List<ConfigDifference> differences) {
        public Result {
            notes = List.copyOf(notes);
            detections = List.copyOf(detections);
            differences = differences.stream().sorted(ConfigDifference.ORDER).distinct().toList();
        }

        public Result(ServiceGraph graph, List<String> notes, List<Detection> detections, Coverage coverage) {
            this(graph, notes, detections, coverage, List.of());
        }

        /** Configuration the modules refer to or ship but that was not read; sorted, without repeats. */
        public List<UnreadSource> unreadSources() {
            return coverage.unreadSources();
        }
    }

    private record Module(Path root, String path, String name, SpringProperties props, EdgesHint hint) {}

    private ProjectCollector() {}

    public static Result collect(Path dir) {
        return collect(dir, DefaultsKb.classpath(), Detector.classpath());
    }

    public static Result collect(Path dir, DefaultsKb kb, Detector detector) {
        return collect(dir, kb, detector, Map.of());
    }

    /**
     * ADR 0016: with dumps of running services, the graph is the one that runs, and {@link Result#differences()} lists
     * where it departs from the declared one.
     *
     * @param effective the dump files per service ({@code --effective <service>=<file>}), at most one of each format
     */
    public static Result collect(Path dir, DefaultsKb kb, Detector detector, Map<String, List<Path>> effective) {
        Run declared = run(dir, kb, detector, Map.of());
        if (effective.isEmpty()) {
            return declared.result();
        }
        Path root = dir.toAbsolutePath().normalize();
        Map<String, Effective> dumps = new TreeMap<>();
        effective.forEach((service, files) -> {
            if (!declared.props().containsKey(service)) {
                throw new InvalidSpecException("--effective " + service + "=" + files.get(0) + ": no service module "
                        + "named " + service + " (" + String.join(", ", declared.props().keySet()) + ")");
            }
            dumps.put(service, EffectiveDumps.read(root, service, files, kb));
        });
        Result running = run(dir, kb, detector, dumps).result();
        List<ConfigDifference> differences = new ArrayList<>();
        List<String> notes = new ArrayList<>(running.notes());
        dumps.forEach((service, dump) -> {
            differences.addAll(EffectiveDiff.between(declared.result().graph(), running.graph(), service));
            if (dump.configProps() != null) {
                differences.addAll(EffectiveDiff.compared(service, dump.configProps(), declared.props().get(service)));
            }
            dump.notes().forEach(n -> notes.add(service + ": " + n));
        });
        return new Result(running.graph(), notes.stream().sorted().distinct().toList(), running.detections(),
                running.coverage(), differences);
    }

    /** One collection, with the declared properties of each module. */
    private record Run(Result result, Map<String, SpringProperties> props) {}

    /** @param dumps per service, applied to its declared properties before anything is collected */
    private static Run run(Path dir, DefaultsKb kb, Detector detector, Map<String, Effective> dumps) {
        Path root = dir.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new InvalidSpecException(dir + ": not a directory");
        }
        List<Path> moduleRoots = new ArrayList<>();
        List<Path> manifests = new ArrayList<>();
        List<Path> kubernetes = new ArrayList<>();
        List<Path> samples = new ArrayList<>();
        List<Path> httpRoutes = new ArrayList<>();
        List<Path> libraries = new ArrayList<>();
        List<Path> proxies = new ArrayList<>();
        boolean labelled = walk(root, moduleRoots, libraries, manifests, kubernetes, samples, httpRoutes, proxies);
        if (moduleRoots.isEmpty()) {
            throw new InvalidSpecException(dir + ": no service module found (a directory with " + EDGES_HINT
                    + ", src/main/resources/application.yml or a Spring Boot application in src/main/java)"
                    + (libraries.isEmpty() ? "" : "; " + libraries.size() + " director"
                            + (libraries.size() == 1 ? "y" : "ies") + " with src/main/java and no Spring Boot "
                            + "application skipped"));
        }

        List<String> notes = new ArrayList<>();
        libraries.forEach(l -> notes.add(relative(root, l) + ": not a service module: src/main/java with no Spring "
                + "Boot application (@SpringBootApplication, SpringApplication.run), no " + EDGES_HINT
                + " and no Spring configuration file (#50)"));
        Map<String, Module> modules = new TreeMap<>();
        for (Path p : moduleRoots) {
            Module m = module(root, p);
            Module other = modules.putIfAbsent(m.name(), m);
            if (other != null) {
                throw new InvalidSpecException("service " + m.name() + " is defined by two modules: " + other.path()
                        + " and " + m.path());
            }
        }

        Map<String, SpringProperties> declaredProps = new TreeMap<>();
        modules.replaceAll((name, m) -> {
            declaredProps.put(name, m.props());
            Effective dump = dumps.get(name);
            return dump == null || dump.configProps() == null ? m
                    : new Module(m.root(), m.path(), m.name(), dump.configProps().applyTo(m.props()), m.hint());
        });

        Map<String, List<Mapping>> served = new TreeMap<>();
        for (Module m : modules.values()) {
            RequestMappingScanner.Result scanned = RequestMappingScanner.scan(root, m.root());
            served.put(m.name(), scanned.mappings());
            scanned.notes().forEach(n -> notes.add(m.name() + ": " + n));
        }

        List<Detection> detections = new ArrayList<>();
        List<UnreadSource> unread = new ArrayList<>();
        for (Module m : modules.values()) {
            detections.addAll(detector.detect(root, m.root(), m.name(), m.props()));
            m.props().unread().forEach(u -> unread.add(new UnreadSource(m.name(), u.kind(), u.reference(),
                    u.evidence())));
        }
        Map<Path, String> moduleNames = new TreeMap<>();
        modules.values().forEach(m -> moduleNames.put(m.root(), m.name()));
        Detector.Deployment deployed = detector.detectDeployment(root,
                Stream.concat(kubernetes.stream(), proxies.stream()).distinct().sorted().toList(), moduleNames);
        detections.addAll(deployed.detections());
        notes.addAll(deployed.notes());

        // defaults checked on another version than the module declares say so (#51, ADR 0025)
        Map<String, DefaultsKb> defaults = new TreeMap<>();
        modules.forEach((name, m) -> defaults.put(name, kb.forProject(LibraryVersions.read(root, m.root()))));

        // Spring AI (#19, ADR 0019): edges to external providers, outside the HTTP client and Istio layers
        List<Edge> externalEdges = new ArrayList<>();
        Set<String> external = new TreeSet<>();
        for (Module m : sortedByPath(modules)) {
            SpringAiCollector.Result ai = SpringAiCollector.collect(root, m.root(), m.name(), m.props(), m.hint(), kb);
            externalEdges.addAll(ai.edges());
            external.addAll(ai.external());
            ai.notes().forEach(n -> notes.add(m.name() + ": " + n));
            if (ai.modelled()) {
                detections.removeIf(d -> d.service().equals(m.name()) && d.mechanism().equals(SPRING_AI_MECHANISM));
            }
        }

        List<Edge> edges = new ArrayList<>();
        List<List<String>> searched = new ArrayList<>();
        Map<EdgeKey, Layer> httpLayers = new LinkedHashMap<>();
        List<EdgesHint> hints = new ArrayList<>();
        List<GatewayCollector.Result> gateways = new ArrayList<>();
        for (Module m : sortedByPath(modules)) {
            DefaultsKb own = defaults.get(m.name());
            Customizations customizations =
                    CustomizerScanner.scan(root, m.root().resolve("src/main/java"), own).get(Factory.REACTIVE);
            WrappedCalls wrapped = new WrappedCalls(BreakerCallScanner.scan(root, m.root().resolve("src/main/java")),
                    SpringCloudCircuitBreakers.of(m.props(), customizations, own), own);
            if (m.hint() != null) {
                hints.add(m.hint());
                Resilience4jCollector.Result r4j = Resilience4jCollector.collect(root, m.root(), m.props(), m.hint(), own);
                edges.addAll(wrapped.aroundHinted(r4j.edges(), m.hint()));
                r4j.edges().forEach(e -> searched.add(List.of("resilience4j", "http-client")));
                r4j.notes().forEach(n -> notes.add(m.name() + ": " + n));
                r4j.unmapped().forEach(u -> notes.add(m.name() + ": " + u + " is annotated but no "
                        + EDGES_HINT + " entry names it; not analysed"));
                HttpClientCollector.Result http = HttpClientCollector.collect(m.props(), m.hint(), own);
                httpLayers.putAll(http.layers());
                http.notes().forEach(n -> notes.add(m.name() + ": " + n));
            }
            if (GatewayCollector.configuresGateway(m.props())) {
                GatewayCollector.Result gateway = GatewayCollector.collect(m.props(), m.name(), served, m.hint(),
                        customizations, own);
                gateways.add(gateway);
                edges.addAll(gateway.edges());
                gateway.edges().forEach(e -> searched.add(List.of("spring-cloud-gateway")));
                gateway.notes().forEach(n -> notes.add(m.name() + ": " + n));
            }
            HttpClientCollector.Discovered found = HttpClientCollector.discover(m.name(),
                    ClientCallScanner.scan(root, m.root().resolve("src/main/java")), modules.keySet(), m.hint(),
                    m.props(), own, wrapped::layersFor, springRetry(root, m.root()));
            wrapped.notes().forEach(n -> notes.add(m.name() + ": " + n));
            edges.addAll(found.edges());
            // code-found edges are searched for Spring Cloud CircuitBreaker runs too (#18)
            found.edges().forEach(e -> searched.add(List.of(WrappedCalls.KIND, "http-client")));
            httpLayers.putAll(found.http().layers());
            found.http().notes().forEach(n -> notes.add(m.name() + ": " + n));
        }

        IstioCollector.Result istio = null;
        if (!manifests.isEmpty() || labelled) {
            manifests = Stream.concat(manifests.stream(), httpRoutes.stream()).sorted().toList();
            istio = IstioCollector.collect(root, manifests, Set.copyOf(httpRoutes), kb);
            notes.addAll(istio.notes());
        } else {
            // other meshes implement HTTPRoute too (ADR 0018)
            IstioCollector.collect(root, httpRoutes, Set.copyOf(httpRoutes), kb).routes().stream()
                    .filter(r -> r.kind() == Kind.HTTP_ROUTE)
                    .forEach(r -> notes.add(r.evidence() + ": HTTPRoute for " + r.to() + " is not applied; no Istio "
                            + "manifest or data plane label says that Istio implements it"));
        }
        boolean mesh = istio != null;
        DataPlane.Result dataPlane = null;
        if (labelled) {
            Set<String> names = new TreeSet<>(modules.keySet());
            edges.forEach(e -> {
                names.add(e.from());
                names.add(e.to());
            });
            dataPlane = DataPlane.collect(root, kubernetes, names, kb);
            notes.addAll(dataPlane.notes());
        }
        Map<String, List<Route>> runningRoutes = new TreeMap<>();
        dumps.forEach((service, dump) -> {
            if (dump.routes() != null) {
                runningRoutes.put(service, dump.routes().routes());
            }
        });
        DeploymentVariants.Result variants = null;
        if (mesh && !labelled) {
            Set<String> names = new TreeSet<>(modules.keySet());
            edges.forEach(e -> {
                names.add(e.from());
                names.add(e.to());
            });
            variants = DeploymentVariants.collect(root,
                    Stream.concat(kubernetes.stream(), samples.stream()).sorted().toList(), manifests.stream()
                    .filter(m -> !httpRoutes.contains(m)).toList(), names);
            notes.addAll(variants.notes());
        }
        GraphAssembler.Result assembled = GraphAssembler.assemble(edges,
                new HttpClientCollector.Result(httpLayers, List.of()), istio, runningRoutes, dataPlane, variants);
        notes.addAll(assembled.notes());
        List<Edge> allEdges = new ArrayList<>(assembled.edges());
        allEdges.addAll(externalEdges);
        externalEdges.forEach(e -> searched.add(List.of(SpringAiCollector.KIND)));
        defaults.forEach((name, own) -> notes.addAll(otherVersions(name, own.otherVersions(), allEdges)));
        if (mesh && !externalEdges.isEmpty()) {
            notes.add("edges to external callees (" + String.join(", ", external) + ") get no Istio layer: the "
                    + "Istio manifests describe the services of the mesh (ADR 0019)");
        }
        ServiceAssembler.Result services = ServiceAssembler.assemble(allEdges, hints, gateways, external);
        notes.addAll(services.notes());

        Coverage coverage = new Coverage("collected from " + modules.size() + " service module"
                + (modules.size() == 1 ? "" : "s"),
                sourcesRead(root, modules, services.graph(), dumps),
                manifestsRead(root, manifests, dataPlane, variants),
                edgeSearches(allEdges, searched, e -> !external.contains(e.to())
                        && (mesh || runningRoutes.containsKey(e.from()))),
                unread.stream().sorted(UnreadSource.ORDER).distinct().toList());
        return new Run(new Result(services.graph(), notes.stream().sorted().distinct().toList(),
                detections.stream().sorted(Detection.ORDER).distinct().toList(), coverage), declaredProps);
    }

    /** One note per library whose defaults, checked on another version, are in the edges from {@code service}. */
    private static List<String> otherVersions(String service, List<OtherVersion> libraries, List<Edge> edges) {
        String used = edges.stream().filter(e -> e.from().equals(service)).map(Edge::toString)
                .collect(Collectors.joining("\n"));
        return libraries.stream().filter(o -> used.contains(o.projectUses()))
                .map(o -> service + ": " + o.library() + " defaults were checked on " + o.checkedOn() + "; "
                        + o.projectUses() + ", where they may differ (#51)").toList();
    }

    /** Every service of the graph, with the files of its module that were read; none when it has no module. */
    private static List<ServiceSources> sourcesRead(Path root, Map<String, Module> modules, ServiceGraph graph,
            Map<String, Effective> dumps) {
        TreeSet<String> names = new TreeSet<>(modules.keySet());
        names.addAll(graph.services().keySet());
        List<ServiceSources> out = new ArrayList<>();
        for (String name : names) {
            Module m = modules.get(name);
            List<String> read = new ArrayList<>();
            if (m != null) {
                if (m.hint() != null) {
                    read.add(relative(root, m.root().resolve(EDGES_HINT)));
                }
                BUILD_FILES.stream().map(m.root()::resolve).filter(Files::isRegularFile)
                        .forEach(f -> read.add(relative(root, f)));
                Path java = m.root().resolve("src/main/java");
                if (Files.isDirectory(java)) {
                    read.add(relative(root, java) + "/");
                }
                read.addAll(m.props().files());
            }
            if (dumps.containsKey(name)) {
                read.addAll(dumps.get(name).files());
            }
            out.add(new ServiceSources(name, read.stream().sorted().distinct().toList()));
        }
        return out;
    }

    /** @param searched per edge, in the order of {@code edges}, the layer kinds its collectors look for */
    private static List<EdgeSearch> edgeSearches(List<Edge> edges, List<List<String>> searched,
            java.util.function.Predicate<Edge> mesh) {
        List<EdgeSearch> out = new ArrayList<>();
        for (int i = 0; i < edges.size(); i++) {
            Edge e = edges.get(i);
            List<String> kinds = new ArrayList<>(searched.get(i));
            if (mesh.test(e)) {
                kinds.add("istio");
            }
            out.add(new EdgeSearch(e.location(), e.operation(), kinds, e.layers().stream().map(Layer::kind).toList()));
        }
        return out.stream().sorted(EDGE_ORDER).distinct().toList();
    }

    private static List<Module> sortedByPath(Map<String, Module> modules) {
        return modules.values().stream().sorted((a, b) -> a.path().compareTo(b.path())).toList();
    }

    private static Module module(Path root, Path dir) {
        String path = root.equals(dir) ? "." : relative(root, dir);
        SpringProperties props = SpringProperties.forService(root, dir);
        Path hintFile = dir.resolve(EDGES_HINT);
        String hintName = relative(root, hintFile);
        EdgesHint hint = Files.isRegularFile(hintFile) ? EdgesHint.load(hintFile, hintName) : null;

        Optional<Property> appName = props.get("spring", "application", "name")
                .filter(p -> !p.isPlaceholder() && p.text() != null);
        String name;
        if (hint != null) {
            name = hint.service();
            if (appName.isPresent() && !appName.get().text().equals(name)) {
                throw new InvalidSpecException(hintName + ": service " + name + " but spring.application.name is "
                        + appName.get().text() + " (" + appName.get().evidence() + ")");
            }
        } else {
            name = appName.map(Property::text).orElse(dir.getFileName().toString());
        }
        return new Module(dir, path, name, props, hint);
    }

    private static String relative(Path root, Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }

    /**
     * Whether spring-retry is on the module's classpath, as far as its build files say (#130): a compile or runtime
     * dependency on {@code org.springframework.retry:spring-retry} in its {@code pom.xml}, its parent's, or its Gradle
     * build. Not declared is UNKNOWN: another dependency may bring it.
     */
    static Val<Boolean> springRetry(Path root, Path module) {
        List<Path> files = new ArrayList<>(List.of(module.resolve("pom.xml"), module.resolve("build.gradle"),
                module.resolve("build.gradle.kts")));
        if (module.getParent() != null && module.getParent().startsWith(root)) {
            files.add(module.getParent().resolve("pom.xml"));
        }
        List<String> read = new ArrayList<>();
        for (Path f : files) {
            if (!Files.isRegularFile(f)) {
                continue;
            }
            String name = relative(root, f);
            read.add(name);
            List<String> lines;
            try {
                lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new InvalidSpecException(name + ": cannot read: " + e.getMessage(), e);
            }
            int managed = 0;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                managed += line.contains("<dependencyManagement>") ? 1 : 0;
                managed -= line.contains("</dependencyManagement>") ? 1 : 0;
                boolean declared = name.endsWith("pom.xml")
                        ? line.contains("<artifactId>spring-retry</artifactId>") && managed == 0
                                && !testScoped(lines, i)
                        : line.contains("org.springframework.retry:spring-retry")
                                && !line.strip().startsWith("test") && !line.strip().startsWith("//");
                if (declared) {
                    return Val.explicit(true, name + ":" + (i + 1) + " (org.springframework.retry:spring-retry)");
                }
            }
        }
        return Val.unknown("org.springframework.retry:spring-retry is not declared in "
                + (read.isEmpty() ? "a build file" : String.join(", ", read))
                + "; another dependency may bring it");
    }

    /** Whether the POM dependency around line {@code i} has the scope test or provided. */
    private static boolean testScoped(List<String> lines, int i) {
        int start = i;
        while (start > 0 && !lines.get(start).contains("<dependency>")) {
            start--;
        }
        for (int j = start; j < lines.size(); j++) {
            String l = lines.get(j);
            if (l.contains("<scope>test</scope>") || l.contains("<scope>provided</scope>")) {
                return true;
            }
            if (l.contains("</dependency>")) {
                return false;
            }
        }
        return false;
    }

    /** A directory with an edges hint or a Spring configuration file. */
    private static boolean isModule(Path dir) {
        Path resources = dir.resolve("src/main/resources");
        return Files.isRegularFile(dir.resolve(EDGES_HINT))
                || SpringProperties.SERVICE_CONFIG_FILES.stream()
                        .anyMatch(f -> Files.isRegularFile(resources.resolve(f)));
    }

    /**
     * Whether the Java code under {@code java} starts a Spring Boot application: a library or a tool next to the
     * services (a shared {@code common} module, sources under {@code docs}) is not a service (#50).
     */
    private static boolean bootApplication(Path java) {
        try (Stream<Path> files = Files.walk(java)) {
            return files.filter(f -> f.toString().endsWith(".java") && Files.isRegularFile(f)).anyMatch(f -> {
                try {
                    String text = Files.readString(f, StandardCharsets.UTF_8);
                    return text.contains("@SpringBootApplication") || text.contains("SpringApplication.run(");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            throw new InvalidSpecException(java + ": cannot read: " + e.getMessage(), e);
        }
    }

    /**
     * The Istio manifests, then the other manifests data plane labels were read from, and the workload manifests of
     * the deployment variants when they kept a service out of the mesh (ADR 0024), sorted together.
     */
    private static List<String> manifestsRead(Path root, List<Path> manifests, DataPlane.Result dataPlane,
            DeploymentVariants.Result variants) {
        TreeSet<String> out = manifests.stream().map(p -> relative(root, p))
                .collect(Collectors.toCollection(TreeSet::new));
        if (dataPlane != null) {
            out.addAll(dataPlane.files());
        }
        if (variants != null && !variants.outside().isEmpty()) {
            out.addAll(variants.files());
        }
        return List.copyOf(out);
    }

    /**
     * @param kubernetes collects every YAML file outside {@code src} that looks like a Kubernetes manifest
     * @param samples    collects every {@code .yaml.sample} / {@code .yml.sample} file outside {@code src} that looks
     *                   like a Kubernetes manifest: a script turns it into the manifest it applies, so it is read for
     *                   deployment variants only (ADR 0024)
     * @param httpRoutes collects the YAML files with a Gateway API route that are no Istio manifests
     * @return whether one of them has Istio data plane labels (ADR 0017)
     */
    private static boolean walk(Path root, List<Path> modules, List<Path> libraries, List<Path> manifests,
            List<Path> kubernetes, List<Path> samples, List<Path> httpRoutes, List<Path> proxies) {
        boolean[] labelled = {false};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    if (!dir.equals(root) && (name.startsWith(".") || SKIPPED.contains(name))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (name.equals("src") && modules.contains(dir.getParent())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (isModule(dir)) {
                        modules.add(dir);
                    } else if (Files.isDirectory(dir.resolve("src/main/java"))) {
                        (bootApplication(dir.resolve("src/main/java")) ? modules : libraries).add(dir);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String name = file.getFileName().toString();
                    if (attrs.isRegularFile() && name.matches(".*\\.ya?ml\\.sample")) {
                        String text = Files.readString(file, StandardCharsets.UTF_8);
                        if (text.contains("apiVersion:") && text.contains("kind:")) {
                            samples.add(file);
                        }
                    }
                    if (attrs.isRegularFile() && name.matches(".*\\.conf(\\.template)?")
                            && Detector.isProxyConfig(name, new String(Files.readAllBytes(file),
                                    StandardCharsets.UTF_8))) {
                        proxies.add(file);
                    }
                    if (attrs.isRegularFile() && name.matches(".*\\.ya?ml") && !name.equals(EDGES_HINT)) {
                        String text = Files.readString(file, StandardCharsets.UTF_8);
                        if (Detector.isProxyConfig(name, text)) {
                            proxies.add(file);
                        }
                        if (ISTIO_MARKERS.stream().anyMatch(text::contains)) {
                            manifests.add(file);
                        } else if (HTTP_ROUTE.matcher(text).find() && text.contains("gateway.networking.k8s.io/")) {
                            httpRoutes.add(file);
                        }
                        if (text.contains("apiVersion:") && text.contains("kind:")) {
                            kubernetes.add(file);
                            labelled[0] |= DataPlane.MARKERS.stream().anyMatch(text::contains);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new InvalidSpecException(root + ": cannot list: " + e.getMessage(), e);
        }
        modules.sort(null);
        libraries.sort(null);
        manifests.sort(null);
        kubernetes.sort(null);
        samples.sort(null);
        httpRoutes.sort(null);
        return labelled[0];
    }
}
