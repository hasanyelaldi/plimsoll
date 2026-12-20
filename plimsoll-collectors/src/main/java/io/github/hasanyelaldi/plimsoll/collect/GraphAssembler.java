package io.github.hasanyelaldi.plimsoll.collect;

import io.github.hasanyelaldi.plimsoll.collect.http.HttpClientCollector;
import io.github.hasanyelaldi.plimsoll.collect.istio.DataPlane;
import io.github.hasanyelaldi.plimsoll.collect.istio.DataPlane.Mode;
import io.github.hasanyelaldi.plimsoll.collect.istio.DeploymentVariants;
import io.github.hasanyelaldi.plimsoll.collect.istio.IstioCollector;
import io.github.hasanyelaldi.plimsoll.collect.istio.IstioCollector.Kind;
import io.github.hasanyelaldi.plimsoll.collect.istio.IstioCollector.Route;
import io.github.hasanyelaldi.plimsoll.model.Durations;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.RetryConditions;
import io.github.hasanyelaldi.plimsoll.model.RetryPolicy;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Merges collector outputs onto the edges they apply to, so that one edge carries every layer a call passes
 * through, outermost first: the caller's Resilience4j decorators, then its HTTP client, then the Istio sidecar.
 *
 * <p>Edges come from code (the Resilience4j collector and its edges hint). A VirtualService names only the
 * callee, so its routes are matched by {@link Edge#to()} and apply to every caller. When Istio manifests are
 * given, every callee is assumed to be in the mesh: one without a VirtualService gets Istio's default policy,
 * and a note says so.
 *
 * <p>A host with several HTTP routes picks one per request by its match conditions, which an edge does not
 * describe. A field on which the routes agree is kept; a field on which they differ is UNKNOWN and names the
 * candidates. Nothing is picked for the caller.
 *
 * <p>ADR 0016: the routes read from a caller's sidecar dump are the ones that run for that caller. On an edge from
 * it they replace the declared Istio layer, or add one when no manifest put the callee in the mesh. An edge to a
 * callee the dump has no route for keeps its declared layers, with a note.
 *
 * <p>ADR 0017: with data plane labels read, an edge gets no Istio layer when its caller has neither a sidecar nor
 * ambient mode, or is in ambient mode while its callee has no waypoint. A caller whose mode is not known keeps the
 * layer, with a note.
 *
 * <p>ADR 0024: without data plane labels, an edge gets no Istio layer when its caller is deployed only by deployment
 * variants that come without an Istio manifest, while another variant comes with one.
 */
public final class GraphAssembler {

    private static final String ISTIO = "istio";

    /**
     * @param edges in the order of the input edges
     * @param notes callees assumed to be in the mesh, then routes no edge calls; each group sorted by callee
     */
    public record Result(List<Edge> edges, List<String> notes) {
        public Result {
            edges = List.copyOf(edges);
            notes = List.copyOf(notes);
        }
    }

    private GraphAssembler() {}

    /** @param istio the Istio collector's output, or {@code null} when the graph has no mesh */
    public static Result assemble(List<Edge> edges, IstioCollector.Result istio) {
        return assemble(edges, null, istio);
    }

    /**
     * @param http  the HTTP client collector's output, or {@code null} when no client is known
     * @param istio the Istio collector's output, or {@code null} when the graph has no mesh
     */
    public static Result assemble(List<Edge> edges, HttpClientCollector.Result http, IstioCollector.Result istio) {
        return assemble(edges, http, istio, Map.of());
    }

    /**
     * @param running per caller, the routes read from a dump of its sidecar (ADR 0016)
     */
    public static Result assemble(List<Edge> edges, HttpClientCollector.Result http, IstioCollector.Result istio,
            Map<String, List<Route>> running) {
        return assemble(edges, http, istio, running, null);
    }

    /** @param dataPlane the data plane mode of each service (ADR 0017), or {@code null} when no labels were read */
    public static Result assemble(List<Edge> edges, HttpClientCollector.Result http, IstioCollector.Result istio,
            Map<String, List<Route>> running, DataPlane.Result dataPlane) {
        return assemble(edges, http, istio, running, dataPlane, null);
    }

    /**
     * @param variants the deployment variants of the directory (ADR 0024), or {@code null} when they are not read;
     *                 not read when {@code dataPlane} is given
     */
    public static Result assemble(List<Edge> edges, HttpClientCollector.Result http, IstioCollector.Result istio,
            Map<String, List<Route>> running, DataPlane.Result dataPlane, DeploymentVariants.Result variants) {
        if (http != null) {
            edges = edges.stream().map(e -> http.layerFor(e).map(l -> withLayer(e, l)).orElse(e)).toList();
        }
        if (istio == null && running.isEmpty()) {
            return new Result(edges, List.of());
        }
        Map<String, List<Route>> routesByCallee = new LinkedHashMap<>();
        for (Route r : istio == null ? List.<Route>of() : istio.routes()) {
            routesByCallee.computeIfAbsent(r.to(), k -> new ArrayList<>()).add(r);
        }
        Map<String, Layer> layerByCallee = new TreeMap<>();
        routesByCallee.forEach((to, routes) -> layerByCallee.put(to, merged(to, routes)));

        List<Edge> out = new ArrayList<>();
        Set<String> meshDefault = new TreeSet<>();
        Set<String> called = new TreeSet<>();
        Set<String> calledFromDump = new TreeSet<>();
        Set<String> runningNotes = new TreeSet<>();
        Set<String> dataPlaneNotes = new TreeSet<>();
        Set<String> bypassed = new TreeSet<>();
        Set<String> outside = new TreeSet<>();
        for (Edge e : edges) {
            List<Route> dumped = running.getOrDefault(e.from(), List.of()).stream()
                    .filter(r -> r.to().equals(e.to())).toList();
            if (!dumped.isEmpty()) {
                calledFromDump.add(e.from() + "→" + e.to());
                called.add(e.to());
                out.add(withLayer(e, merged(e.to(), dumped)));
                continue;
            }
            if (running.containsKey(e.from())) {
                runningNotes.add(e.from() + ": the dump of its sidecar has no route to " + e.to() + "; "
                        + (istio == null ? "no Istio layer is added" : "the declared Istio layer is kept"));
            }
            if (istio == null) {
                out.add(e);
                continue;
            }
            if (dataPlane != null && !proxied(e, dataPlane,
                    routesByCallee.getOrDefault(e.to(), List.of()).stream().anyMatch(r -> r.kind() == Kind.VIRTUAL_SERVICE),
                    dataPlaneNotes)) {
                bypassed.add(e.to());
                out.add(e);
                continue;
            }
            if (dataPlane == null && variants != null && variants.outsideMesh(e.from())) {
                outside.add(e.from() + ": no Istio layer on its calls; " + variants.reason(e.from()) + " (#49)");
                bypassed.add(e.to());
                out.add(e);
                continue;
            }
            Layer istioLayer = layerByCallee.get(e.to());
            if (istioLayer == null) {
                istioLayer = istio.meshDefault();
                meshDefault.add(e.to());
            }
            called.add(e.to());
            out.add(withLayer(e, istioLayer));
        }

        List<String> notes = new ArrayList<>();
        for (String to : meshDefault) {
            notes.add(to + ": no VirtualService; assumed to be in the mesh, so the Istio default retry policy applies");
        }
        new TreeMap<>(routesByCallee).forEach((to, routes) -> {
            if (!called.contains(to)) {
                notes.add(to + ": HTTP routes at " + routes.stream().map(Route::evidence).collect(Collectors.joining(", "))
                        + " are not applied; " + (bypassed.contains(to)
                                ? "no collected call to " + to + " passes a proxy that applies them"
                                : "no collected edge calls " + to));
            }
        });
        notes.addAll(runningNotes);
        notes.addAll(dataPlaneNotes);
        notes.addAll(outside);
        new TreeMap<>(running).forEach((from, routes) -> {
            Map<String, List<String>> unused = new TreeMap<>();
            routes.stream().filter(r -> !calledFromDump.contains(from + "→" + r.to()))
                    .forEach(r -> unused.computeIfAbsent(r.to(), k -> new ArrayList<>()).add(r.evidence()));
            unused.forEach((to, at) -> notes.add(from + ": routes to " + to + " in the dump of its sidecar ("
                    + String.join(", ", at) + ") are not applied; no collected edge from " + from + " calls " + to));
        });
        return new Result(out, notes);
    }

    /**
     * ADR 0017: whether a proxy that applies HTTP policy sits on {@code e}. Adds a note for an edge without one and
     * for a decision taken on an unknown mode.
     */
    private static boolean proxied(Edge e, DataPlane.Result dataPlane, boolean virtualService, Set<String> notes) {
        Val<Mode> mode = dataPlane.mode(e.from());
        Val<Boolean> waypoint = dataPlane.waypoint(e.to());
        String edge = e.from() + "→" + e.to();
        if (!mode.isKnown()) {
            notes.add(e.from() + ": data plane mode not known (" + mode.evidence() + "); assumed to have a sidecar, "
                    + "so the Istio layer applies to its calls");
            return true;
        }
        switch (mode.value()) {
            case SIDECAR -> {
                if (Boolean.TRUE.equals(waypoint.value())) {
                    notes.add(edge + ": " + e.to() + " has a waypoint (" + waypoint.evidence() + ") and " + e.from()
                            + " a sidecar; one Istio layer is kept, whether both proxies retry is not modelled");
                }
                return true;
            }
            case AMBIENT -> {
                if (!waypoint.isKnown()) {
                    notes.add(edge + ": " + e.from() + " is in ambient mode (" + mode.evidence() + ") and whether "
                            + e.to() + " has a waypoint is not known (" + waypoint.evidence()
                            + "); the Istio layer is kept");
                    return true;
                }
                if (waypoint.value()) {
                    if (virtualService) {
                        notes.add(edge + ": the VirtualService of " + e.to() + " applies through its waypoint ("
                                + waypoint.evidence() + "), which Istio supports as Alpha");
                    }
                    return true;
                }
                notes.add(edge + ": no Istio layer; " + e.from() + " is in ambient mode (" + mode.evidence() + ") and "
                        + e.to() + " has no waypoint (" + waypoint.evidence() + "), so only ztunnel (L4) is on the "
                        + "path");
                return false;
            }
            default -> {
                notes.add(edge + ": no Istio layer; " + e.from() + " has no sidecar and is not in ambient mode ("
                        + mode.evidence() + ")");
                return false;
            }
        }
    }

    /** {@code e} with {@code inner} as its new innermost layer. */
    private static Edge withLayer(Edge e, Layer inner) {
        List<Layer> layers = new ArrayList<>(e.layers());
        layers.add(inner);
        return e.withLayers(layers);
    }

    private static Layer merged(String to, List<Route> routes) {
        if (routes.size() == 1) {
            return routes.get(0).layer();
        }
        RetryPolicy retry = new RetryPolicy(
                agreed(to, routes, "totalAttempts", p -> p.retry().totalAttempts()),
                agreed(to, routes, "perTryTimeout", p -> p.retry().perTryTimeout()),
                agreed(to, routes, "initialBackoff", p -> p.retry().initialBackoff()),
                agreed(to, routes, "multiplier", p -> p.retry().multiplier()),
                agreed(to, routes, "maxBackoff", p -> p.retry().maxBackoff()),
                agreed(to, routes, "jitter", p -> p.retry().jitter()),
                agreed(to, routes, "retryOn", p -> p.retry().retryOn()));
        return new Layer(ISTIO, retry, agreed(to, routes, "overallTimeout", Layer::overallTimeout),
                new RetryConditions(agreed(to, routes, "retried failure classes", l -> l.conditions().retried()),
                        agreed(to, routes, "givesUpAs", l -> l.conditions().givesUpAs())));
    }

    private static <T> Val<T> agreed(String to, List<Route> routes, String name, Function<Layer, Val<T>> field) {
        List<Val<T>> values = routes.stream().map(r -> field.apply(r.layer())).toList();
        Val<T> first = values.get(0);
        if (values.stream().allMatch(v -> Objects.equals(v.value(), first.value()))) {
            return new Val<>(first.value(), first.source(),
                    first.evidence() + "; same in all " + routes.size() + " HTTP routes of " + to);
        }
        List<String> candidates = new ArrayList<>();
        for (int i = 0; i < routes.size(); i++) {
            Val<T> v = values.get(i);
            candidates.add(routes.get(i).route() + " at " + routes.get(i).evidence() + ": "
                    + (v.isKnown() ? show(v.value()) : "UNKNOWN"));
        }
        return Val.unknown(to + " has " + routes.size() + " HTTP routes with different " + name + " ("
                + String.join(", ", candidates) + "); which one applies depends on the "
                + (routes.stream().anyMatch(r -> r.kind() == Kind.NONE) ? "caller" : "request match"));
    }

    private static String show(Object value) {
        return switch (value) {
            case Duration d -> Durations.format(d);
            case Set<?> set -> set.stream().map(String::valueOf).sorted().collect(Collectors.joining(",", "[", "]"));
            default -> String.valueOf(value);
        };
    }
}
