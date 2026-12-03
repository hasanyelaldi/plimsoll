package io.github.hasanyelaldi.plimsoll.analysis;

import io.github.hasanyelaldi.plimsoll.model.ObservedCall;
import io.github.hasanyelaldi.plimsoll.model.Source;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Figures counted in traces (ADR 0020), each the most over the requests the traces show. A sample, never a bound:
 * a figure says "at least this much happened".
 *
 * @param tries         per {@code from→to}: the calls on that pair in one request of {@code from}
 * @param amplification per service {@code v}: the calls on {@code v} in one request the system served
 */
record ObservedFigures(Map<String, Figure> tries, Map<String, Figure> amplification) {

    static final ObservedFigures NONE = new ObservedFigures(Map.of(), Map.of());

    /**
     * @param count the most calls in one request
     * @param first the first call, in {@link ObservedCall#ORDER}, of the first request (in trace id, then span id
     *              order) that has {@code count} calls; its span is the evidence
     */
    record Figure(int count, ObservedCall first) {

        UsedValue value(String name) {
            return new UsedValue(name, String.valueOf(count), Source.OBSERVED, first.evidence());
        }
    }

    static ObservedFigures of(List<ObservedCall> calls) {
        List<ObservedCall> ordered = calls.stream().sorted(ObservedCall.ORDER).distinct().toList();
        return new ObservedFigures(
                most(ordered, c -> c.from() + "→" + c.to(), ObservedCall::requestOrSelf),
                most(ordered, ObservedCall::to, ObservedCall::entryOrSelf));
    }

    static String pair(String from, String to) {
        return from + "→" + to;
    }

    private static Map<String, Figure> most(List<ObservedCall> ordered, Function<ObservedCall, String> key,
            Function<ObservedCall, String> request) {
        Map<String, Map<String, List<ObservedCall>>> groups = new TreeMap<>();
        for (ObservedCall c : ordered) {
            groups.computeIfAbsent(key.apply(c), k -> new TreeMap<>())
                    .computeIfAbsent(c.traceId() + "\u0000" + request.apply(c), k -> new ArrayList<>()).add(c);
        }
        Map<String, Figure> out = new TreeMap<>();
        groups.forEach((k, perRequest) -> {
            Figure best = null;
            for (List<ObservedCall> g : perRequest.values()) {
                if (best == null || g.size() > best.count()) {
                    best = new Figure(g.size(), g.get(0));
                }
            }
            out.put(k, best);
        });
        return out;
    }
}
