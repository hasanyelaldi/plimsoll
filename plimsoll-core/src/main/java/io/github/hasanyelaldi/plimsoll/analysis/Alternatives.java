package io.github.hasanyelaldi.plimsoll.analysis;

import io.github.hasanyelaldi.plimsoll.model.Edge;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntFunction;

/**
 * The edges of one service grouped by choice and alternative (ADR 0012, ADR 0022). An edge without a choice is made
 * by every request; of each choice, one request makes the edges of one alternative. An edge of a choice without
 * {@link Edge#alternatives()} is an alternative of its own; an edge in several alternatives counts in each.
 */
final class Alternatives {

    /** The edges of one alternative, in edge order; {@code name} is null for an edge that is its own alternative. */
    record Alternative(String name, List<Integer> edges) {}

    private Alternatives() {}

    /**
     * Per choice name (sorted), its alternatives in the order of their first edge.
     *
     * @param indices indices into {@code edges}, all from one service, in increasing order
     */
    static Map<String, List<Alternative>> of(List<Integer> indices, List<Edge> edges) {
        Map<String, Map<String, List<Integer>>> grouped = new TreeMap<>();
        for (int i : indices) {
            Edge e = edges.get(i);
            if (e.choice() == null) {
                continue;
            }
            Map<String, List<Integer>> alternatives = grouped.computeIfAbsent(e.choice().value(),
                    k -> new LinkedHashMap<>());
            // "\0" cannot appear in a name read from a spec or code, so an edge's own key never meets a name.
            Set<String> keys = e.alternatives() == null ? Set.of("\0" + i) : e.alternatives().value();
            for (String key : keys.stream().sorted().toList()) {
                alternatives.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
            }
        }
        Map<String, List<Alternative>> out = new TreeMap<>();
        grouped.forEach((choice, alternatives) -> {
            List<Alternative> list = new ArrayList<>();
            alternatives.forEach((key, members) -> list.add(new Alternative(key.startsWith("\0") ? null : key,
                    List.copyOf(members))));
            list.sort((a, b) -> Integer.compare(a.edges().get(0), b.edges().get(0)));
            out.put(choice, List.copyOf(list));
        });
        return out;
    }

    /** Edges without a choice, in edge order. */
    static List<Integer> free(List<Integer> indices, List<Edge> edges) {
        return indices.stream().filter(i -> edges.get(i).choice() == null).toList();
    }

    /** The calls of one alternative: the sum over its edges. */
    static BigInteger calls(Alternative a, IntFunction<BigInteger> calls) {
        BigInteger sum = BigInteger.ZERO;
        for (int i : a.edges()) {
            sum = sum.add(calls.apply(i));
        }
        return sum;
    }

    /** The alternative with the most calls, the first on a tie. */
    static Alternative most(List<Alternative> alternatives, IntFunction<BigInteger> calls) {
        Alternative best = null;
        BigInteger most = null;
        for (Alternative a : alternatives) {
            BigInteger c = calls(a, calls);
            if (most == null || c.compareTo(most) > 0) {
                best = a;
                most = c;
            }
        }
        return best;
    }

    /**
     * {@code Σ calls} over the edges without a choice plus, per choice, the most over its alternatives of the sum
     * within each.
     */
    static BigInteger total(List<Integer> indices, List<Edge> edges, IntFunction<BigInteger> calls) {
        BigInteger sum = BigInteger.ZERO;
        for (int i : free(indices, edges)) {
            sum = sum.add(calls.apply(i));
        }
        for (List<Alternative> alternatives : of(indices, edges).values()) {
            sum = sum.add(calls(most(alternatives, calls), calls));
        }
        return sum;
    }
}
