package io.github.hasanyelaldi.plimsoll.model;

import java.util.Comparator;
import java.util.Objects;

/**
 * One call seen in traces (ADR 0020): a client span in {@code from} with a server span of {@code to} under it, or,
 * without one, a client span whose {@code server.address} names {@code to}. Each try that reached the callee is one
 * call. Never put into the graph.
 *
 * @param operation the callee's method and route, e.g. {@code GET /owners/{ownerId}}, or {@code null}
 * @param traceId   lowercase hex
 * @param spanId    the span that shows the call: the callee's server span, or the client span without one
 * @param evidence  {@code <file>:<line> (trace <traceId>, span <spanId>)}
 */
public record ObservedCall(String from, String to, String operation, String traceId, String spanId,
        String evidence) {

    /** From, then to, then trace id, then span id. */
    public static final Comparator<ObservedCall> ORDER = Comparator.comparing(ObservedCall::from)
            .thenComparing(ObservedCall::to)
            .thenComparing(ObservedCall::traceId)
            .thenComparing(ObservedCall::spanId);

    public ObservedCall {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(spanId, "spanId");
        Objects.requireNonNull(evidence, "evidence");
    }

    /** {@code (trace <traceId>, span <spanId>)} as evidence ends with. */
    public static String evidence(String file, int line, String traceId, String spanId) {
        return file + ":" + line + " (trace " + traceId + ", span " + spanId + ")";
    }
}
