package io.github.hasanyelaldi.plimsoll.analysis;

import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.FailureClass;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.Service;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.jgrapht.Graph;
import org.jgrapht.alg.connectivity.KosarajuStrongConnectivityInspector;
import org.jgrapht.graph.DirectedPseudograph;
import org.jgrapht.traverse.TopologicalOrderIterator;

/**
 * PLM-A1 Amplification. Upper bound assuming every try fails and failure propagates upward.
 * For an entry {@code s}: {@code L(s) = 1}, {@code L(v) = Σ L(u) × E(u→v) × fanout(u→v)} over edges into
 * {@code v}, where {@code E} is the product of {@code totalAttempts} over the edge's layers. In topological
 * order this sums every path, so diamonds are counted once per path.
 *
 * <p>Edges from one service with the same {@link Edge#choice()} are alternatives: one request takes at most one of
 * them (ADR 0012). Per target {@code v}, the calls one request to {@code u} causes on {@code v} are
 * {@code R_v(u) = Σ E·fanout·R_v(to)} over the other edges of {@code u} plus, per choice, the largest
 * {@code E·fanout·R_v(to)} among its edges; {@code R_v(v) = 1} and {@code L(v) = R_v(entry)}. Without choices this
 * is the sum above. Each service gets its own worst choice, so every {@code L(v)} is still an upper bound. An
 * alternative may hold several edges (ADR 0022): per choice the largest is then the most over its alternatives of
 * the sum within each; an edge without {@link Edge#alternatives()} is an alternative of its own.
 *
 * <p>A cycle reachable from an entry makes the bound infinite: {@code ERROR UNBOUNDED}. Every service
 * reachable from such a cycle is unbounded too; the rest is still computed exactly.
 *
 * <p>An UNKNOWN attempt count or fanout is counted as 1, so the result is a lower bound and is tagged.
 *
 * <p>Per failure class (ADR 0014): {@code L_c(v)} is the same sum with {@link Attempts#tries} for a failure of class
 * {@code c} at {@code v} on the edges into {@code v}; above them the class is unknown, so they keep their bound.
 * A finding shows these figures when every layer on the edges into {@code v} has known conditions and some class
 * is below {@code L(v)}. The severity stays on {@code L(v)}.
 */
final class AmplificationRule {

    static final String ID = "PLM-A1";

    record Outcome(List<ServiceAmplification> services, List<Finding> findings) {}

    /** One topological pass from one entry. Edge objects in the graphs are indices into the edge list. */
    private record Run(
            String entry,
            Graph<String, Integer> dag,
            List<String> topo,
            Map<String, BigInteger> load,
            Map<String, Set<String>> unknowns) {}

    private AmplificationRule() {}

    static Outcome evaluate(ServiceGraph graph, AnalysisOptions options) {
        return evaluate(graph, options, ObservedFigures.NONE);
    }

    /** @param observed figures from traces, added to the detail of a finding; they change no figure (ADR 0020) */
    static Outcome evaluate(ServiceGraph graph, AnalysisOptions options, ObservedFigures observed) {
        List<Edge> edges = graph.edges();
        List<String> entries = graph.services().values().stream()
                .filter(Service::entry)
                .map(Service::name)
                .sorted()
                .toList();

        Graph<String, Integer> all = reachableGraph(graph, entries);
        List<Finding> findings = new ArrayList<>();

        // Cycles and everything downstream of them.
        List<Set<String>> cycles = cyclicComponents(all);
        Set<String> cyclic = new TreeSet<>();
        cycles.forEach(cyclic::addAll);
        Set<String> unbounded = walk(cyclic, all, false, v -> true);
        for (Set<String> cycle : cycles) {
            findings.add(unboundedFinding(cycle, all, graph, entries, unbounded));
        }

        // Exact loads for everything else, one pass per entry.
        Map<String, Run> best = new TreeMap<>();
        Map<String, String> unboundedVia = new TreeMap<>();
        List<Run> runs = new ArrayList<>();
        for (String entry : entries) {
            for (String v : walk(Set.of(entry), all, false, v -> true)) {
                if (unbounded.contains(v)) {
                    unboundedVia.putIfAbsent(v, entry);
                }
            }
            if (unbounded.contains(entry)) {
                continue;
            }
            Run run = run(entry, all, graph, unbounded);
            runs.add(run);
            for (var e : run.load().entrySet()) {
                Run current = best.get(e.getKey());
                if (current == null || e.getValue().compareTo(current.load().get(e.getKey())) > 0) {
                    best.put(e.getKey(), run);
                }
            }
        }

        List<ServiceAmplification> services = new ArrayList<>();
        for (String v : all.vertexSet()) { // vertex set is sorted by name
            if (unbounded.contains(v)) {
                services.add(new ServiceAmplification(v, unboundedVia.get(v), null, true, List.of()));
                continue;
            }
            Run run = best.get(v);
            List<String> unknown = List.copyOf(run.unknowns().get(v));
            BigInteger value = run.load().get(v);
            services.add(new ServiceAmplification(v, run.entry(), value, false, unknown));
            if (value.compareTo(BigInteger.valueOf(options.maxAmplification())) > 0) {
                findings.add(loadFinding(v, run, runs, all, graph, options, observed, Severity.ERROR));
            } else if (!unknown.isEmpty()) {
                findings.add(loadFinding(v, run, runs, all, graph, options, observed, Severity.INFO));
            }
        }
        return new Outcome(services, findings);
    }

    // ---- graph construction ------------------------------------------------

    private static Graph<String, Integer> reachableGraph(ServiceGraph graph, List<String> entries) {
        Map<String, List<String>> next = new TreeMap<>();
        for (Edge e : graph.edges()) {
            next.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
        }
        Set<String> reachable = new TreeSet<>(entries);
        Deque<String> todo = new ArrayDeque<>(entries);
        while (!todo.isEmpty()) {
            for (String v : next.getOrDefault(todo.pop(), List.of())) {
                if (reachable.add(v)) {
                    todo.push(v);
                }
            }
        }
        Graph<String, Integer> g = new DirectedPseudograph<>(Integer.class);
        reachable.forEach(g::addVertex);
        for (int i = 0; i < graph.edges().size(); i++) {
            Edge e = graph.edges().get(i);
            if (reachable.contains(e.from())) {
                g.addEdge(e.from(), e.to(), i);
            }
        }
        return g;
    }

    private static List<Set<String>> cyclicComponents(Graph<String, Integer> g) {
        List<Set<String>> cycles = new ArrayList<>();
        for (Set<String> component : new KosarajuStrongConnectivityInspector<>(g).stronglyConnectedSets()) {
            String any = component.iterator().next();
            if (component.size() > 1 || g.containsEdge(any, any)) {
                cycles.add(new TreeSet<>(component));
            }
        }
        cycles.sort((a, b) -> a.iterator().next().compareTo(b.iterator().next()));
        return cycles;
    }

    /** Vertices reachable from {@code starts} (inclusive), following edges forward or backward. */
    private static Set<String> walk(
            Collection<String> starts, Graph<String, Integer> g, boolean backward,
            Predicate<String> allowed) {
        Set<String> seen = new TreeSet<>();
        Deque<String> todo = new ArrayDeque<>();
        for (String s : starts) {
            if (allowed.test(s) && seen.add(s)) {
                todo.push(s);
            }
        }
        while (!todo.isEmpty()) {
            String u = todo.pop();
            Set<Integer> step = backward ? g.incomingEdgesOf(u) : g.outgoingEdgesOf(u);
            for (int i : step) {
                String v = backward ? g.getEdgeSource(i) : g.getEdgeTarget(i);
                if (allowed.test(v) && seen.add(v)) {
                    todo.push(v);
                }
            }
        }
        return seen;
    }

    // ---- computation --------------------------------------------------------

    private static Run run(String entry, Graph<String, Integer> all, ServiceGraph graph, Set<String> unbounded) {
        List<Edge> edges = graph.edges();
        Set<String> sub = walk(Set.of(entry), all, false, v -> !unbounded.contains(v));
        Graph<String, Integer> dag = new DirectedPseudograph<>(Integer.class);
        sub.forEach(dag::addVertex);
        for (int i : new TreeSet<>(all.edgeSet())) {
            if (sub.contains(all.getEdgeSource(i)) && sub.contains(all.getEdgeTarget(i))) {
                dag.addEdge(all.getEdgeSource(i), all.getEdgeTarget(i), i);
            }
        }
        List<String> topo = new ArrayList<>();
        new TopologicalOrderIterator<>(dag).forEachRemaining(topo::add);

        Map<String, Set<String>> unknowns = new TreeMap<>();
        for (String v : sub) {
            unknowns.put(v, new TreeSet<>());
        }
        for (String u : topo) {
            for (int i : new TreeSet<>(dag.outgoingEdgesOf(u))) {
                Edge e = edges.get(i);
                String v = dag.getEdgeTarget(i);
                unknowns.get(v).addAll(unknowns.get(u));
                unknowns.get(v).addAll(Attempts.unknownAttempts(graph.location(e), e));
                if (!e.fanout().isKnown()) {
                    unknowns.get(v).add(fanoutName(graph, e));
                }
            }
        }
        Map<String, BigInteger> load = new TreeMap<>();
        for (String v : sub) {
            load.put(v, perRequest(v, dag, topo, edges, i -> weight(edges.get(i))).get(entry));
        }
        return new Run(entry, dag, topo, load, unknowns);
    }

    /**
     * {@code R_v(u)} for every {@code u} of the DAG: calls on {@code v} per request to {@code u}.
     *
     * @param weight calls per call of the edge with this index: tries × fanout
     */
    private static Map<String, BigInteger> perRequest(String v, Graph<String, Integer> dag, List<String> topo,
            List<Edge> edges, IntFunction<BigInteger> weight) {
        Map<String, BigInteger> r = new TreeMap<>();
        for (int k = topo.size() - 1; k >= 0; k--) {
            String u = topo.get(k);
            if (u.equals(v)) {
                r.put(u, BigInteger.ONE);
                continue;
            }
            List<Integer> out = List.copyOf(new TreeSet<>(dag.outgoingEdgesOf(u)));
            r.put(u, Alternatives.total(out, edges, i -> weight.apply(i).multiply(r.get(dag.getEdgeTarget(i)))));
        }
        return r;
    }

    /**
     * The edges that make {@code L(v)}: every edge that reaches {@code v}, except that of each choice only the edges
     * of the alternative with the most calls on {@code v} are kept, the first in edge order on a tie.
     */
    private static Set<Integer> chosen(String v, Run run, List<Edge> edges) {
        Map<String, BigInteger> r = perRequest(v, run.dag(), run.topo(), edges, i -> weight(edges.get(i)));
        Set<Integer> out = new TreeSet<>();
        for (String u : run.topo()) {
            List<Integer> outgoing = List.copyOf(new TreeSet<>(run.dag().outgoingEdgesOf(u)));
            IntFunction<BigInteger> calls = i -> weight(edges.get(i)).multiply(r.get(run.dag().getEdgeTarget(i)));
            for (int i : Alternatives.free(outgoing, edges)) {
                if (calls.apply(i).signum() > 0) {
                    out.add(i);
                }
            }
            for (List<Alternatives.Alternative> alternatives : Alternatives.of(outgoing, edges).values()) {
                for (int i : Alternatives.most(alternatives, calls).edges()) {
                    if (calls.apply(i).signum() > 0) {
                        out.add(i);
                    }
                }
            }
        }
        return out;
    }

    private static BigInteger weight(Edge e) {
        return attempts(e).multiply(fanout(e));
    }

    /** Product of the known totalAttempts of the edge's layers; UNKNOWN counts as 1. */
    private static BigInteger attempts(Edge e) {
        BigInteger product = BigInteger.ONE;
        for (Layer layer : e.layers()) {
            if (Attempts.known(layer)) {
                product = product.multiply(BigInteger.valueOf(layer.retry().totalAttempts().value()));
            }
        }
        return product;
    }

    /** UNKNOWN counts as 1. */
    private static BigInteger fanout(Edge e) {
        return e.fanout().isKnown() ? BigInteger.valueOf(e.fanout().value()) : BigInteger.ONE;
    }

    private static String fanoutName(ServiceGraph graph, Edge e) {
        return graph.location(e) + " fanout";
    }

    // ---- findings -------------------------------------------------------------

    private static Finding loadFinding(String v, Run run, List<Run> runs, Graph<String, Integer> all,
            ServiceGraph graph, AnalysisOptions options, ObservedFigures observed, Severity severity) {
        List<Edge> edges = graph.edges();
        Set<String> ancestors = walk(Set.of(v), run.dag(), true, x -> true);
        Set<Integer> chosen = chosen(v, run, edges);
        Map<String, BigInteger> along = new TreeMap<>();
        along.put(run.entry(), BigInteger.ONE);
        for (String u : run.topo()) {
            for (int i : new TreeSet<>(run.dag().outgoingEdgesOf(u))) {
                if (chosen.contains(i) && along.containsKey(u)) {
                    along.merge(run.dag().getEdgeTarget(i), along.get(u).multiply(weight(edges.get(i))),
                            BigInteger::add);
                }
            }
        }
        List<String> contributors = run.topo().stream()
                .filter(s -> along.containsKey(s) && !s.equals(v) && !s.equals(run.entry()))
                .toList();
        boolean lowerBound = !run.unknowns().get(v).isEmpty();

        StringBuilder detail = new StringBuilder(lowerBound ? "at least ×" : "×").append(run.load().get(v));
        if (!contributors.isEmpty()) {
            detail.append(" (");
            for (int i = 0; i < contributors.size(); i++) {
                detail.append(i == 0 ? "" : ", ").append(contributors.get(i)).append(" ×").append(along.get(contributors.get(i)));
            }
            detail.append(')');
        }
        detail.append(", limit ").append(options.maxAmplification());
        Service service = graph.services().get(v);
        if (service != null && service.external()) {
            detail.append("; external callee");
        }
        for (String alternatives : alternatives(v, run, edges)) {
            detail.append("; ").append(alternatives);
        }
        Map<FailureClass, BigInteger> perClass = perClass(v, runs, all, edges);
        String byClass = byClass(v, perClass, run.load().get(v));
        if (!byClass.isEmpty()) {
            detail.append("; ").append(byClass);
        }
        List<UsedValue> seen = observed(v, all, graph, observed, detail);
        if (severity == Severity.INFO) {
            detail.append("; the real value may be higher");
        }

        List<UsedValue> values = new ArrayList<>();
        for (int i : new TreeSet<>(run.dag().edgeSet())) {
            if (ancestors.contains(run.dag().getEdgeSource(i)) && ancestors.contains(run.dag().getEdgeTarget(i))) {
                values.addAll(edgeValues(graph, edges.get(i)));
            }
        }
        if (!byClass.isEmpty()) {
            for (int i : new TreeSet<>(all.incomingEdgesOf(v))) {
                values.addAll(Attempts.conditionValues(graph.location(edges.get(i)), edges.get(i)));
            }
        }
        values.addAll(seen);
        return new Finding(ID, severity, v, detail.toString(), values, List.copyOf(run.unknowns().get(v)));
    }

    /**
     * "; observed up to ×5" when traces show calls at {@code v}, and "; observed up to 3 tries per request on u→v" for
     * each edge into {@code v} with an UNKNOWN fanout that traces show (ADR 0020). Appends to {@code detail} and
     * returns the values used.
     */
    private static List<UsedValue> observed(String v, Graph<String, Integer> all, ServiceGraph graph,
            ObservedFigures observed, StringBuilder detail) {
        List<UsedValue> values = new ArrayList<>();
        ObservedFigures.Figure calls = observed.amplification().get(v);
        if (calls != null) {
            detail.append("; observed up to ×").append(calls.count());
            values.add(calls.value(v + " calls in one request"));
        }
        Set<String> pairs = new TreeSet<>();
        for (int i : all.incomingEdgesOf(v)) {
            Edge e = graph.edges().get(i);
            if (!e.fanout().isKnown()) {
                pairs.add(ObservedFigures.pair(e.from(), e.to()));
            }
        }
        for (String pair : pairs) {
            ObservedFigures.Figure tries = observed.tries().get(pair);
            if (tries != null) {
                String from = pair.substring(0, pair.indexOf('→'));
                detail.append("; observed up to ").append(tries.count())
                        .append(tries.count() == 1 ? " try" : " tries").append(" per request on ").append(pair);
                values.add(tries.value(pair + " tries in one request of " + from));
            }
        }
        return values;
    }

    /**
     * {@code L_c(v)} per failure class {@code c} at {@code v}, the most over the entries; empty unless every layer on
     * the edges into {@code v} has known conditions.
     */
    private static Map<FailureClass, BigInteger> perClass(String v, List<Run> runs, Graph<String, Integer> all,
            List<Edge> edges) {
        if (!all.incomingEdgesOf(v).stream().allMatch(i -> Attempts.conditionsKnown(edges.get(i)))) {
            return Map.of();
        }
        Map<FailureClass, BigInteger> out = new LinkedHashMap<>();
        for (FailureClass c : FailureClass.values()) {
            BigInteger most = BigInteger.ZERO;
            for (Run run : runs) {
                if (!run.dag().containsVertex(v)) {
                    continue;
                }
                IntFunction<BigInteger> weight = i -> run.dag().getEdgeTarget(i).equals(v)
                        ? BigInteger.valueOf(Attempts.tries(edges.get(i), c)).multiply(fanout(edges.get(i)))
                        : weight(edges.get(i));
                most = most.max(perRequest(v, run.dag(), run.topo(), edges, weight).get(run.entry()));
            }
            out.put(c, most);
        }
        return out;
    }

    /**
     * "by failure class at v: ×9 for not-sent, ×3 for any other class": classes with the same figure are grouped,
     * the largest group (the first on a tie) last as "any other class". Empty when no class is below {@code L(v)}.
     */
    private static String byClass(String v, Map<FailureClass, BigInteger> perClass, BigInteger bound) {
        if (perClass.values().stream().noneMatch(x -> x.compareTo(bound) < 0)) {
            return "";
        }
        Map<BigInteger, List<FailureClass>> groups = new LinkedHashMap<>();
        perClass.forEach((c, x) -> groups.computeIfAbsent(x, k -> new ArrayList<>()).add(c));
        BigInteger rest = null;
        for (var g : groups.entrySet()) {
            if (rest == null || g.getValue().size() > groups.get(rest).size()) {
                rest = g.getKey();
            }
        }
        List<String> parts = new ArrayList<>();
        for (var g : groups.entrySet()) {
            if (!g.getKey().equals(rest)) {
                parts.add("×" + g.getKey() + " for " + g.getValue().stream().map(FailureClass::id)
                        .collect(Collectors.joining(" or ")));
            }
        }
        parts.add("×" + rest + (groups.size() == 1 ? " for every class" : " for any other class"));
        return "by failure class at " + v + ": " + String.join(", ", parts);
    }

    /**
     * "max over 2 alternatives of requests of gw", per choice of which at least two alternatives have an edge that
     * reaches {@code v}; the alternative with the most calls on {@code v} is named when it has a name (ADR 0022).
     */
    private static List<String> alternatives(String v, Run run, List<Edge> edges) {
        Set<String> ancestors = walk(Set.of(v), run.dag(), true, x -> true);
        Map<String, BigInteger> r = perRequest(v, run.dag(), run.topo(), edges, i -> weight(edges.get(i)));
        List<String> out = new ArrayList<>();
        for (String u : run.topo()) {
            if (!ancestors.contains(u)) {
                continue;
            }
            List<Integer> outgoing = List.copyOf(new TreeSet<>(run.dag().outgoingEdgesOf(u)));
            IntFunction<BigInteger> calls = i -> weight(edges.get(i)).multiply(r.get(run.dag().getEdgeTarget(i)));
            Alternatives.of(outgoing, edges).forEach((choice, alternatives) -> {
                List<Alternatives.Alternative> reaching = alternatives.stream()
                        .filter(a -> a.edges().stream().anyMatch(i -> ancestors.contains(run.dag().getEdgeTarget(i))))
                        .toList();
                if (reaching.size() > 1) {
                    Alternatives.Alternative most = Alternatives.most(reaching, calls);
                    out.add("max over " + reaching.size() + " alternatives of " + choice
                            + (most.name() == null ? "" : " (" + most.name() + ")"));
                }
            });
        }
        return out;
    }

    private static Finding unboundedFinding(
            Set<String> cycle, Graph<String, Integer> all, ServiceGraph graph, List<String> entries,
            Set<String> unbounded) {
        List<Edge> edges = graph.edges();
        List<String> reachedFrom = entries.stream()
                .filter(en -> walk(Set.of(en), all, false, v -> true).containsAll(cycle))
                .toList();
        List<String> downstream = unbounded.stream().filter(v -> !cycle.contains(v)).toList();
        String detail = "UNBOUNDED: " + String.join(", ", cycle) + " call"
                + (cycle.size() == 1 ? "s itself" : " each other in a cycle")
                + ", reachable from " + String.join(", ", reachedFrom)
                + (downstream.isEmpty() ? "" : "; also unbounded: " + String.join(", ", downstream));
        List<UsedValue> values = new ArrayList<>();
        for (int i : new TreeSet<>(all.edgeSet())) {
            if (cycle.contains(all.getEdgeSource(i)) && cycle.contains(all.getEdgeTarget(i))) {
                values.addAll(edgeValues(graph, edges.get(i)));
            }
        }
        List<String> unknowns = new ArrayList<>();
        for (UsedValue u : values) {
            if (u.display().equals("UNKNOWN")) {
                unknowns.add(u.name());
            }
        }
        return new Finding(ID, Severity.ERROR, String.join(", ", cycle), detail, values, unknowns);
    }

    private static List<UsedValue> edgeValues(ServiceGraph graph, Edge e) {
        String where = graph.location(e);
        List<UsedValue> values = new ArrayList<>();
        for (int i = 0; i < e.layers().size(); i++) {
            values.add(UsedValue.of(Attempts.layerName(where, e, i) + " totalAttempts", e.layers().get(i).retry().totalAttempts()));
        }
        if (!e.fanout().isKnown() || e.fanout().value() > 1) {
            values.add(UsedValue.of(fanoutName(graph, e), e.fanout()));
        }
        if (e.choice() != null) {
            values.add(UsedValue.of(where + " choice", e.choice()));
        }
        if (e.alternatives() != null) {
            values.add(UsedValue.of(where + " alternatives", e.alternatives()));
        }
        return values;
    }
}
