package io.github.hasanyelaldi.plimsoll.collect.istio;

import com.fasterxml.jackson.core.JsonToken;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.io.YamlTree;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Entry;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.MapNode;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Node;
import io.github.hasanyelaldi.plimsoll.io.YamlTree.Scalar;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * ADR 0024: the deployment variants of a directory, for repositories that deploy their services in several ways.
 *
 * <p>A <b>deployment variant</b> is a directory that directly holds Kubernetes workload manifests (Deployment,
 * StatefulSet, DaemonSet). It deploys a service of the graph when one of its workloads is named after it, or has an
 * {@code app} / {@code app.kubernetes.io/name} label with its name (on the workload or its pod template). A variant
 * comes with Istio when an Istio manifest is in its directory or in a directory above it.
 *
 * <p>When at least one variant comes with Istio, a service whose workloads are all in variants without Istio is
 * deployed only outside the mesh: its calls get no Istio layer. A service no workload manifest deploys is assumed to
 * be in the mesh, as before. When no variant comes with Istio (the Istio manifests sit apart from every workload), the
 * manifests do not say which deployment they belong to and nothing changes.
 */
public final class DeploymentVariants {

    private static final Set<String> WORKLOADS = Set.of("Deployment", "StatefulSet", "DaemonSet");
    private static final List<String> NAME_LABELS = List.of("app", "app.kubernetes.io/name");

    /**
     * @param variants per variant directory (relative to the base, {@code .} for the base itself), the services of
     *                 the graph it deploys
     * @param istio    the variants that come with Istio, each with the Istio manifests that cover it
     * @param outside  per service deployed only outside the mesh, the workloads that deploy it
     * @param files    the manifests that deployed a service of the graph, sorted
     */
    public record Result(Map<String, Set<String>> variants, Map<String, List<String>> istio,
            Map<String, List<String>> outside, List<String> files) {
        public Result {
            variants = Map.copyOf(variants);
            istio = Map.copyOf(istio);
            outside = Map.copyOf(outside);
            files = List.copyOf(files);
        }

        public boolean outsideMesh(String service) {
            return outside.containsKey(service);
        }

        /** Why {@code service}'s calls get no Istio layer; only for a service {@link #outsideMesh outside} it. */
        public String reason(String service) {
            TreeSet<String> withIstio = new TreeSet<>(istio.keySet());
            return "its workloads (" + String.join(", ", outside.get(service)) + ") are only in deployment variants "
                    + "without an Istio manifest; the Istio manifests come with " + String.join(", ", withIstio);
        }

        /** One note per variant: what it deploys and whether it comes with Istio; empty when nothing changes. */
        public List<String> notes() {
            if (istio.isEmpty()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            new TreeMap<>(variants).forEach((dir, services) -> out.add("deployment variant " + dir + " deploys "
                    + services.size() + " service" + (services.size() == 1 ? "" : "s") + " of the graph, "
                    + (istio.containsKey(dir) ? "with Istio (" + String.join(", ", istio.get(dir)) + ")"
                            : "without an Istio manifest") + " (#49)"));
            return out;
        }
    }

    private record Workload(String service, String at, String dir) {}

    private DeploymentVariants() {}

    /**
     * @param base       evidence paths and variant directories are relative to it
     * @param kubernetes Kubernetes manifests; one that cannot be parsed is skipped
     * @param manifests  the Istio manifests
     * @param graph      the services to resolve
     */
    public static Result collect(Path base, List<Path> kubernetes, List<Path> manifests, Collection<String> graph) {
        Path root = base.toAbsolutePath().normalize();
        List<Workload> workloads = new ArrayList<>();
        for (Path p : kubernetes) {
            String file = relative(root, p);
            String text;
            try {
                text = Files.readString(p, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new InvalidSpecException(file + ": cannot read: " + e.getMessage(), e);
            }
            List<Node> docs;
            try {
                docs = YamlTree.parseAll(text, file);
            } catch (InvalidSpecException e) {
                continue;
            }
            String dir = directory(root, p);
            for (Node doc : docs) {
                if (doc instanceof MapNode m) {
                    workload(m, file, dir, graph).ifPresent(workloads::add);
                }
            }
        }

        Map<String, Set<String>> variants = new TreeMap<>();
        workloads.forEach(w -> variants.computeIfAbsent(w.dir(), k -> new TreeSet<>()).add(w.service()));
        Map<String, List<String>> istio = new TreeMap<>();
        for (String dir : variants.keySet()) {
            List<String> covering = manifests.stream()
                    .filter(m -> covers(directory(root, m), dir))
                    .map(m -> relative(root, m)).sorted().toList();
            if (!covering.isEmpty()) {
                istio.put(dir, covering);
            }
        }
        Map<String, List<String>> outside = new TreeMap<>();
        if (!istio.isEmpty()) {
            Map<String, List<Workload>> byService = new TreeMap<>();
            workloads.forEach(w -> byService.computeIfAbsent(w.service(), k -> new ArrayList<>()).add(w));
            byService.forEach((service, ws) -> {
                if (ws.stream().noneMatch(w -> istio.containsKey(w.dir()))) {
                    outside.put(service, ws.stream().map(Workload::at).sorted().toList());
                }
            });
        }
        List<String> files = workloads.stream().map(w -> w.at().substring(0, w.at().indexOf(':')))
                .sorted().distinct().toList();
        return new Result(variants, istio, outside, files);
    }

    private static Optional<Workload> workload(MapNode m, String file, String dir, Collection<String> graph) {
        String kind = text(m, "kind");
        if (kind == null || !WORKLOADS.contains(kind) || text(m, "apiVersion") == null) {
            return Optional.empty();
        }
        Entry metaEntry = m.entries().get("metadata");
        MapNode metadata = map(m, "metadata");
        String name = metadata == null ? null : text(metadata, "name");
        if (name == null) {
            return Optional.empty();
        }
        List<String> names = new ArrayList<>();
        names.add(name);
        names.addAll(labels(metadata));
        MapNode spec = map(m, "spec");
        MapNode template = spec == null ? null : map(spec, "template");
        MapNode pod = template == null ? null : map(template, "metadata");
        if (pod != null) {
            names.addAll(labels(pod));
        }
        String at = file + ":" + metaEntry.keyLine() + " " + kind + " " + name;
        return names.stream().filter(graph::contains).findFirst().map(s -> new Workload(s, at, dir));
    }

    private static List<String> labels(MapNode metadata) {
        MapNode labels = map(metadata, "labels");
        if (labels == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String key : NAME_LABELS) {
            String value = text(labels, key);
            if (value != null) {
                out.add(value);
            }
        }
        return out;
    }

    /** Whether an Istio manifest in {@code istioDir} covers the variant {@code dir}: the same directory or one above. */
    private static boolean covers(String istioDir, String dir) {
        return istioDir.equals(".") || istioDir.equals(dir) || dir.startsWith(istioDir + "/");
    }

    private static String directory(Path root, Path file) {
        Path parent = file.toAbsolutePath().normalize().getParent();
        String dir = root.relativize(parent).toString().replace('\\', '/');
        return dir.isEmpty() ? "." : dir;
    }

    private static String relative(Path root, Path file) {
        return root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private static MapNode map(MapNode m, String key) {
        Entry e = m.entries().get(key);
        return e != null && e.value() instanceof MapNode child ? child : null;
    }

    private static String text(MapNode m, String key) {
        Entry e = m.entries().get(key);
        return e != null && e.value() instanceof Scalar s && s.token() != JsonToken.VALUE_NULL ? s.text() : null;
    }
}
