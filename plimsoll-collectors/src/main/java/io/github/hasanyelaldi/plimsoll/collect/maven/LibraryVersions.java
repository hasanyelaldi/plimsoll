package io.github.hasanyelaldi.plimsoll.collect.maven;

import io.github.hasanyelaldi.plimsoll.collect.maven.MavenPom.Dependency;
import io.github.hasanyelaldi.plimsoll.collect.maven.MavenPom.Value;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.io.YamlTree;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.ListNode;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.MapNode;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Node;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Scalar;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ADR 0025: the library versions a Maven module declares, for the libraries of {@code kb/defaults}. A version comes
 * from, in this order:
 *
 * <ol>
 *   <li>a dependency of the library with a version of its own;
 *   <li>a dependency-management entry for one of its artifacts or its BOM;
 *   <li>the Spring Cloud release train or Spring Boot version, through {@code kb/versions/boms.yaml}. This gives the
 *       major.minor version only.
 * </ol>
 *
 * <p>Read from the module's POM and the POM at {@code ../pom.xml} when the module names it as its parent. Nothing is
 * downloaded. A version that cannot be read (no POM, Gradle, an unresolved property, a pre-release or unlisted BOM
 * line) is absent.
 */
public final class LibraryVersions {

    /**
     * @param versions the version, or the candidates when the BOM line changed it
     * @param evidence where the POM says so, e.g. {@code pom.xml:160 (spring-cloud-dependencies Hoxton.SR12)}
     */
    public record Found(List<String> versions, String evidence) {
        public Found {
            versions = List.copyOf(versions);
        }

        /** The major.minor of each version, e.g. {@code 5.0}. */
        public List<String> minors() {
            return versions.stream().map(LibraryVersions::minor).distinct().toList();
        }
    }

    public static final LibraryVersions NONE = new LibraryVersions(Map.of());

    /** A component of the BOMs: the KB libraries it stands for and the artifacts that carry its version. */
    private record Component(String name, List<String> kbLibraries, String groupId, List<String> artifactPrefixes) {
        boolean matches(Dependency d) {
            return groupId.equals(d.groupId()) && d.artifactId() != null
                    && artifactPrefixes.stream().anyMatch(d.artifactId()::startsWith);
        }
    }

    private static final String SPRING_CLOUD = "org.springframework.cloud";
    private static final List<Component> COMPONENTS = List.of(
            new Component("spring-cloud-gateway", List.of("spring-cloud-gateway"), SPRING_CLOUD,
                    List.of("spring-cloud-starter-gateway", "spring-cloud-gateway")),
            new Component("spring-cloud-commons", List.of("spring-cloud-loadbalancer",
                    "spring-cloud-loadbalancer-blocking"), SPRING_CLOUD,
                    List.of("spring-cloud-starter-loadbalancer", "spring-cloud-loadbalancer", "spring-cloud-commons")),
            new Component("spring-cloud-circuitbreaker", List.of("spring-cloud-circuitbreaker"), SPRING_CLOUD,
                    List.of("spring-cloud-starter-circuitbreaker", "spring-cloud-circuitbreaker")),
            new Component("resilience4j", List.of("resilience4j-retry", "resilience4j-circuitbreaker",
                    "resilience4j-timelimiter", "resilience4j-spring-boot4"), "io.github.resilience4j",
                    List.of("resilience4j-")),
            new Component("spring-framework", List.of("spring-web"), "org.springframework",
                    List.of("spring-web", "spring-framework-bom")));

    private static final String BOOT_GROUP = "org.springframework.boot";
    private static final String BOOT_BOM = "spring-boot-dependencies";
    private static final String CLOUD_BOM = "spring-cloud-dependencies";
    private static final String TABLE = "kb/versions/boms.yaml";
    private static final Pattern NUMERIC = Pattern.compile("(\\d+\\.\\d+)(\\.\\d+)?(\\.RELEASE)?");
    private static final Pattern NAMED = Pattern.compile("([A-Z][a-z]+)\\.(RELEASE|SR\\d+)");
    private static final Pattern MINOR = Pattern.compile("\\d+\\.\\d+");

    /** {@code <bom> <line> <component>} to its versions. */
    private static final Map<String, List<String>> BOMS = table();

    private final TreeMap<String, Found> byLibrary;

    private LibraryVersions(Map<String, Found> byLibrary) {
        this.byLibrary = new TreeMap<>(byLibrary);
    }

    /** @param library a library of {@code kb/defaults} */
    public Optional<Found> of(String library) {
        return Optional.ofNullable(byLibrary.get(library));
    }

    /** The libraries with a known version, sorted. */
    public Set<String> libraries() {
        return Collections.unmodifiableSet(byLibrary.keySet());
    }

    public static LibraryVersions read(Path root, Path module) {
        Optional<MavenPom> pom = MavenPom.read(root, module);
        if (pom.isEmpty()) {
            return NONE;
        }
        List<MavenPom> poms = inherited(pom.get());
        Map<String, Found> out = new TreeMap<>();
        for (Component c : COMPONENTS) {
            find(c, poms).ifPresent(f -> c.kbLibraries().forEach(l -> out.put(l, f)));
        }
        return new LibraryVersions(out);
    }

    /** The first {@code major.minor} in {@code version}, or {@code version} itself. */
    public static String minor(String version) {
        Matcher m = MINOR.matcher(version);
        return m.find() ? m.group() : version;
    }

    /** The module's POM, then the one above it if that is the parent it names. */
    private static List<MavenPom> inherited(MavenPom pom) {
        List<MavenPom> out = new ArrayList<>(List.of(pom));
        MavenPom p = pom;
        while (p.parent() != null && p.declaredParent() != null && p.parent().artifactId() != null
                && p.parent().artifactId().equals(p.declaredParent().artifactId())) {
            p = p.parent();
            out.add(p);
        }
        return out;
    }

    private static Optional<Found> find(Component c, List<MavenPom> poms) {
        MavenPom module = poms.get(0);
        for (boolean managed : new boolean[] {false, true}) {
            for (MavenPom p : poms) {
                for (Dependency d : managed ? p.managed() : p.dependencies()) {
                    if (c.matches(d) && d.version() != null && !"test".equals(d.scope())) {
                        return module.resolve(d.version(), d.evidence())
                                .map(v -> new Found(List.of(v.text()), v.evidence() + " (" + d.artifactId() + ")"));
                    }
                }
            }
        }
        if (c.name().equals("spring-framework")) {
            return framework(poms);
        }
        for (MavenPom p : poms) {
            for (Dependency d : p.managed()) {
                if (SPRING_CLOUD.equals(d.groupId()) && CLOUD_BOM.equals(d.artifactId())) {
                    return fromBom(CLOUD_BOM, module, d, c);
                }
            }
        }
        return Optional.empty();
    }

    /** Spring Framework comes with Spring Boot; its parent POM lets a property override the version. */
    private static Optional<Found> framework(List<MavenPom> poms) {
        MavenPom module = poms.get(0);
        for (MavenPom p : poms) {
            for (Dependency d : p.managed()) {
                if (BOOT_GROUP.equals(d.groupId()) && BOOT_BOM.equals(d.artifactId())) {
                    return fromBom(BOOT_BOM, module, d, COMPONENTS.get(COMPONENTS.size() - 1));
                }
            }
        }
        for (MavenPom p : poms) {
            Dependency d = p.declaredParent();
            if (d != null && BOOT_GROUP.equals(d.groupId()) && "spring-boot-starter-parent".equals(d.artifactId())) {
                for (MavenPom q : poms) {
                    Value v = q.properties().get("spring-framework.version");
                    if (v != null) {
                        return Optional.of(new Found(List.of(v.text()), v.evidence() + " (spring-framework.version)"));
                    }
                }
                return fromBom(BOOT_BOM, module, d, COMPONENTS.get(COMPONENTS.size() - 1));
            }
        }
        return Optional.empty();
    }

    private static Optional<Found> fromBom(String bom, MavenPom module, Dependency d, Component c) {
        return module.resolve(d.version(), d.evidence()).flatMap(v -> line(v.text())
                .map(line -> BOMS.get(key(bom, line, c.name())))
                .map(versions -> new Found(versions, v.evidence() + " (" + d.artifactId() + " " + v.text() + ")")));
    }

    /** {@code Hoxton.SR12} to {@code Hoxton}, {@code 2025.1.0} to {@code 2025.1}; empty for a pre-release. */
    private static Optional<String> line(String version) {
        for (Pattern p : List.of(NUMERIC, NAMED)) {
            Matcher m = p.matcher(version);
            if (m.matches()) {
                return Optional.of(m.group(1));
            }
        }
        return Optional.empty();
    }

    private static String key(String bom, String line, String component) {
        return bom + " " + line + " " + component;
    }

    private static Map<String, List<String>> table() {
        String yaml;
        try (InputStream in = LibraryVersions.class.getClassLoader().getResourceAsStream(TABLE)) {
            if (in == null) {
                throw new IllegalStateException(TABLE + " is not on the classpath");
            }
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (!(YamlTree.parse(yaml, TABLE) instanceof ListNode list)) {
            throw new InvalidSpecException(TABLE + ": must be a list of entries");
        }
        Map<String, List<String>> out = new TreeMap<>();
        for (Node n : list.items()) {
            text(n, "source");
            String key = key(text(n, "bom"), text(n, "line"), text(n, "library"));
            if (out.put(key, List.of(text(n, "version").split(",\\s*"))) != null) {
                throw new InvalidSpecException(TABLE + ":" + n.line() + ": a second entry for " + key);
            }
        }
        return out;
    }

    private static String text(Node n, String key) {
        if (n instanceof MapNode m && m.entries().get(key) != null
                && m.entries().get(key).value() instanceof Scalar s && !s.text().isBlank()) {
            return s.text();
        }
        throw new InvalidSpecException(TABLE + ":" + n.line() + ": entry needs a '" + key + "'");
    }
}
