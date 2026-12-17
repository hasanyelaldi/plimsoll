package io.github.hasanyelaldi.plimsoll.model;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * A call from one service to another. {@code layers} are listed outermost first.
 *
 * @param fanout how many times one request to {@code from} calls {@code to} on this operation; at least 1 when known
 * @param choice the routing decision this edge is one alternative of, e.g. {@code requests of api-gateway}, with the
 *               evidence for it; null when the edge is not an alternative. Edges from one service with the same
 *               choice are mutually exclusive: one request to {@code from} takes at most one of them (ADR 0012).
 * @param alternatives the alternatives of {@code choice} this edge belongs to, e.g. request handlers, with the
 *               evidence for it; null when the edge is an alternative of its own. An alternative may hold several
 *               edges, all made by one request, and an edge may be in several alternatives (ADR 0022).
 */
public record Edge(String from, String to, String operation, Val<Boolean> idempotent, Val<Integer> fanout,
        List<Layer> layers, Val<String> choice, Val<Set<String>> alternatives) {

    /** An edge that is not an alternative of a routing decision. */
    public Edge(String from, String to, String operation, Val<Boolean> idempotent, Val<Integer> fanout,
            List<Layer> layers) {
        this(from, to, operation, idempotent, fanout, layers, null, null);
    }

    /** An edge that is an alternative of its own, or not an alternative when {@code choice} is null. */
    public Edge(String from, String to, String operation, Val<Boolean> idempotent, Val<Integer> fanout,
            List<Layer> layers, Val<String> choice) {
        this(from, to, operation, idempotent, fanout, layers, choice, null);
    }

    public Edge {
        if (choice != null && !choice.isKnown()) {
            throw new IllegalArgumentException("choice is null or known, got UNKNOWN");
        }
        if (alternatives != null) {
            if (choice == null) {
                throw new IllegalArgumentException("alternatives need a choice");
            }
            if (!alternatives.isKnown() || alternatives.value().isEmpty()) {
                throw new IllegalArgumentException("alternatives are null or a known, non-empty set");
            }
            // sorted, so that reports and the order of alternatives never depend on a set's hash order
            alternatives = new Val<>(Collections.unmodifiableSortedSet(new TreeSet<>(alternatives.value())),
                    alternatives.source(), alternatives.evidence());
        }
        Objects.requireNonNull(fanout, "fanout");
        if (fanout.isKnown() && fanout.value() < 1) {
            throw new IllegalArgumentException("fanout must be at least 1, got " + fanout.value());
        }
        layers = List.copyOf(layers);
    }

    /** The same edge with other layers. */
    public Edge withLayers(List<Layer> other) {
        return new Edge(from, to, operation, idempotent, fanout, other, choice, alternatives);
    }

    /** The same edge with another fanout. */
    public Edge withFanout(Val<Integer> other) {
        return new Edge(from, to, operation, idempotent, other, layers, choice, alternatives);
    }

    /** Stable display name, e.g. {@code gateway→orders}. */
    public String location() {
        return from + "→" + to;
    }
}
