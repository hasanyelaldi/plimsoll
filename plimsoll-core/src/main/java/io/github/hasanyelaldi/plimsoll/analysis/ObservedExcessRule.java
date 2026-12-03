package io.github.hasanyelaldi.plimsoll.analysis;

import io.github.hasanyelaldi.plimsoll.analysis.ObservedFigures.Figure;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * PLM-C4 Observed more than the graph allows (ADR 0020). WARN when traces show:
 *
 * <ul>
 *   <li>more tries on {@code A→B} in one request of A than the graph's edges A→B allow, {@code E × fanout} summed
 *       over them (the most of each choice, ADR 0012), when every attempt count and fanout on them is known;
 *   <li>more calls at {@code v} in one request than A1's {@code L(v)}, when it is known and finite.
 * </ul>
 *
 * A layer, a call or a fanout is missing from the graph. Observed figures are a sample, so the other way round (fewer
 * than allowed) says nothing.
 */
final class ObservedExcessRule {

    static final String ID = "PLM-C4";

    private ObservedExcessRule() {}

    static List<Finding> evaluate(ServiceGraph graph, ObservedFigures observed, List<ServiceAmplification> loads) {
        List<Finding> findings = new ArrayList<>();
        Map<String, List<Edge>> byPair = new TreeMap<>();
        for (Edge e : graph.edges()) {
            byPair.computeIfAbsent(ObservedFigures.pair(e.from(), e.to()), k -> new ArrayList<>()).add(e);
        }
        observed.tries().forEach((pair, figure) -> {
            List<Edge> edges = byPair.get(pair);
            if (edges == null) {
                return; // PLM-C3
            }
            BigInteger allowed = allowed(edges);
            if (allowed != null && BigInteger.valueOf(figure.count()).compareTo(allowed) > 0) {
                String from = edges.get(0).from();
                List<UsedValue> values = new ArrayList<>();
                values.add(figure.value(pair + " tries in one request of " + from));
                for (Edge e : edges) {
                    values.addAll(edgeValues(graph, e));
                }
                findings.add(new Finding(ID, Severity.WARN, pair, "observed " + figure.count() + " tries in one "
                        + "request of " + from + ", the graph allows " + allowed, values, List.of()));
            }
        });
        for (ServiceAmplification a : loads) {
            Figure figure = observed.amplification().get(a.service());
            if (figure == null || a.unbounded() || !a.unknowns().isEmpty()) {
                continue;
            }
            if (BigInteger.valueOf(figure.count()).compareTo(a.value()) > 0) {
                findings.add(new Finding(ID, Severity.WARN, a.service(), "observed ×" + figure.count()
                        + " in one request, PLM-A1 bound ×" + a.value(),
                        List.of(figure.value(a.service() + " calls in one request")), List.of()));
            }
        }
        return findings;
    }

    /** Tries per request of the caller the edges allow, or {@code null} when an attempt count or fanout is UNKNOWN. */
    private static BigInteger allowed(List<Edge> edges) {
        BigInteger sum = BigInteger.ZERO;
        Map<String, BigInteger> best = new TreeMap<>();
        for (Edge e : edges) {
            if (!e.fanout().isKnown()) {
                return null;
            }
            BigInteger weight = BigInteger.valueOf(e.fanout().value());
            for (Layer l : e.layers()) {
                if (!Attempts.known(l)) {
                    return null;
                }
                weight = weight.multiply(BigInteger.valueOf(l.retry().totalAttempts().value()));
            }
            if (e.choice() == null) {
                sum = sum.add(weight);
            } else {
                best.merge(e.choice().value(), weight, BigInteger::max);
            }
        }
        for (BigInteger b : best.values()) {
            sum = sum.add(b);
        }
        return sum;
    }

    private static List<UsedValue> edgeValues(ServiceGraph graph, Edge e) {
        String where = graph.location(e);
        List<UsedValue> values = new ArrayList<>();
        for (int i = 0; i < e.layers().size(); i++) {
            values.add(UsedValue.of(Attempts.layerName(where, e, i) + " totalAttempts",
                    e.layers().get(i).retry().totalAttempts()));
        }
        values.add(UsedValue.of(where + " fanout", e.fanout()));
        if (e.choice() != null) {
            values.add(UsedValue.of(where + " choice", e.choice()));
        }
        return values;
    }
}
