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
 * @param request   the request of {@code from} the call was made for: the nearest server span of {@code from} above
 *                  the client span, else the topmost span above it in the trace; {@code null} counts the call as a
 *                  request of its own
 * @param entry     the request the system served: the outermost server span of a graph service above the client
 *                  span, else the topmost span above it; {@code null} counts the call as a request of its own
 */
public record ObservedCall(String from, String to, String operation, String traceId, String spanId,
        String evidence, String request, String entry) {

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

    /** A call whose request and entry are not known: each counts as a request of its own. */
    public ObservedCall(String from, String to, String operation, String traceId, String spanId, String evidence) {
        this(from, to, operation, traceId, spanId, evidence, null, null);
    }

    /** {@link #request()}, or the call's own span id without one. */
    public String requestOrSelf() {
        return request != null ? request : spanId;
    }

    /** {@link #entry()}, or the call's own span id without one. */
    public String entryOrSelf() {
        return entry != null ? entry : spanId;
    }

    /** {@code (trace <traceId>, span <spanId>)} as evidence ends with. */
    public static String evidence(String file, int line, String traceId, String spanId) {
        return file + ":" + line + " (trace " + traceId + ", span " + spanId + ")";
    }
}
