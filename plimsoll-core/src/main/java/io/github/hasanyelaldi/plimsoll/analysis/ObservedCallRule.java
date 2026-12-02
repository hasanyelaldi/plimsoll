package io.github.hasanyelaldi.plimsoll.analysis;

import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.ObservedCall;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import io.github.hasanyelaldi.plimsoll.model.Source;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * PLM-C3 Observed call not in the graph (ADR 0020): a call A→B seen in traces with no edge A→B in the graph. WARN,
 * one finding per pair, with the number of calls and the first three as evidence, in (trace id, span id) order. The
 * graph misses a call, so A1 and the other rules do not count it.
 */
final class ObservedCallRule {

    static final String ID = "PLM-C3";
    static final int EVIDENCE = 3;

    private ObservedCallRule() {}

    static List<Finding> evaluate(ServiceGraph graph, List<ObservedCall> calls) {
        Set<String> edges = graph.edges().stream().map(ObservedCallRule::pair).collect(Collectors.toSet());
        Map<String, List<ObservedCall>> missing = new TreeMap<>();
        calls.stream().sorted(ObservedCall.ORDER).distinct()
                .filter(c -> !edges.contains(c.from() + "→" + c.to()))
                .forEach(c -> missing.computeIfAbsent(c.from() + "→" + c.to(), k -> new ArrayList<>()).add(c));
        List<Finding> findings = new ArrayList<>();
        missing.forEach((pair, seen) -> {
            List<UsedValue> values = seen.stream().limit(EVIDENCE)
                    .map(c -> new UsedValue(pair, c.operation() == null ? "call" : c.operation(),
                            Source.OBSERVED, c.evidence()))
                    .toList();
            findings.add(new Finding(ID, Severity.WARN, pair, seen.size() + (seen.size() == 1 ? " call" : " calls")
                    + " in traces, no edge " + pair + " in the graph", values, List.of()));
        });
        return findings;
    }

    private static String pair(Edge e) {
        return e.from() + "→" + e.to();
    }
}
