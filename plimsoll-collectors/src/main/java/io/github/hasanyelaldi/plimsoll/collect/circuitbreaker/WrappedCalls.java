package io.github.hasanyelaldi.plimsoll.collect.circuitbreaker;

import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.BreakerCallScanner.Unread;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.BreakerCallScanner.Wrap;
import io.github.hasanyelaldi.plimsoll.collect.circuitbreaker.SpringCloudCircuitBreakers.Resolved;
import io.github.hasanyelaldi.plimsoll.collect.http.ClientCallScanner.ClientCall;
import io.github.hasanyelaldi.plimsoll.collect.kb.DefaultsKb;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint.Hint;
import io.github.hasanyelaldi.plimsoll.model.CircuitBreaker;
import io.github.hasanyelaldi.plimsoll.model.Durations;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.RetryConditions;
import io.github.hasanyelaldi.plimsoll.model.RetryPolicy;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The layer a Spring Cloud CircuitBreaker adds to the requests its {@code run} wraps (#18): kind
 * {@code resilience4j}, outside the HTTP client. It runs the call once ({@code SpringCloudCircuitBreakerOracleTest});
 * its TimeLimiter bounds that one try, so it is both the per-try and the overall timeout; it passes the call's error
 * on as it is (KB {@code givesUpAs}); its breaker has the settings {@link SpringCloudCircuitBreakers} resolves for the
 * id. Runs that wrap no request that became an edge are noted.
 *
 * <p>An edge of an {@code edges-hint.yaml} method entry gets the runs around the method and those written in it, and
 * the breaker its {@code circuitBreaker} names, for a run the scanner cannot follow (#98).
 */
public final class WrappedCalls {

    public static final String KIND = "resilience4j";
    private static final String KB = SpringCloudCircuitBreakers.KB;

    private final BreakerCallScanner.Result scanned;
    private final SpringCloudCircuitBreakers breakers;
    private final DefaultsKb kb;
    private final Set<Wrap> used = new LinkedHashSet<>();
    private final List<String> notes = new ArrayList<>();
    /** Breakers taken from a hint alone, per id: each stands for one call site the scanner did not follow. */
    private final Map<String, Integer> hintOnly = new HashMap<>();

    public WrappedCalls(BreakerCallScanner.Result scanned, SpringCloudCircuitBreakers breakers, DefaultsKb kb) {
        this.scanned = scanned;
        this.breakers = breakers;
        this.kb = kb;
    }

    /** No breaker wraps any call. */
    public static WrappedCalls none(DefaultsKb kb) {
        return new WrappedCalls(new BreakerCallScanner.Result(List.of(), List.of()), null, kb);
    }

    /** The breaker layers around a request that becomes an edge, outermost first; call once per edge made. */
    public List<Layer> layersFor(ClientCall call) {
        List<Wrap> around = scanned.wraps().stream()
                .filter(w -> w.covers(call.qualifiedMethod(), call.evidence())).toList();
        return layers(around, call.evidence(), call.host().value());
    }

    /**
     * The edges of the hint's method entries with their breaker layers (#98). A run around the method is outside the
     * layer of its annotations, whose aspects run inside the method's call; a run written in the method is inside it.
     * A {@code circuitBreaker} in the entry wins over a run with another id, and is around the method unless a run
     * with its id is written in it.
     *
     * @param edges one per method entry, in hint order
     */
    public List<Edge> aroundHinted(List<Edge> edges, EdgesHint hint) {
        List<Edge> out = new ArrayList<>();
        for (int i = 0; i < edges.size(); i++) {
            out.add(aroundHinted(edges.get(i), hint.methods().get(i), hint));
        }
        return out;
    }

    private Edge aroundHinted(Edge edge, Hint h, EdgesHint hint) {
        String method = h.qualifiedMethod();
        List<Wrap> outside = scanned.wraps().stream().filter(w -> w.targets(method)).toList();
        // a run in this method around another entry's method belongs to that entry's edge
        List<Wrap> inside = scanned.wraps().stream().filter(w -> method.equals(w.method())
                && hint.methods().stream().noneMatch(other -> w.targets(other.qualifiedMethod()))).toList();
        if (h.circuitBreaker() != null && modelled(h)) {
            String id = h.circuitBreaker().value();
            List<Wrap> found = Stream.concat(outside.stream(), inside.stream()).toList();
            List<Wrap> same = found.stream().filter(w -> id.equals(w.id())).toList();
            found.stream().filter(w -> !id.equals(w.id())).forEach(w -> notes.add(h.circuitBreaker().evidence()
                    + ": the hint names CircuitBreaker '" + id + "' around " + method + "; the run of "
                    + (w.id() == null ? "a CircuitBreaker" : "'" + w.id() + "'") + " found at " + w.create()
                    + " is not applied"));
            used.addAll(found);
            if (same.isEmpty()) {
                hintOnly.merge(id, 1, Integer::sum);
                outside = List.of(new Wrap(id, h.circuitBreaker().evidence(), "", 0, 0, method, null, method, null));
                inside = List.of();
            } else {
                // several call sites may run the method in the same breaker: one request passes through one of them
                used.addAll(same);
                Wrap first = same.get(0);
                outside = outside.contains(first) ? List.of(first) : List.of();
                inside = outside.isEmpty() ? List.of(first) : List.of();
            }
        }
        List<Layer> layers = new ArrayList<>(layers(outside, h.evidence(), h.to()));
        layers.addAll(edge.layers());
        layers.addAll(layers(inside, h.evidence(), h.to()));
        return edge.withLayers(layers);
    }

    /** False, with a note, when the hinted id is created only in ways whose breakers are not modelled. */
    private boolean modelled(Hint h) {
        String id = h.circuitBreaker().value();
        List<Unread> creates = scanned.unread().stream().filter(u -> id.equals(u.id())).toList();
        if (scanned.wraps().stream().anyMatch(w -> id.equals(w.id())) || creates.stream().anyMatch(Unread::modelled)) {
            return true;
        }
        if (creates.isEmpty()) {
            notes.add(h.circuitBreaker().evidence() + ": no reactive create(\"" + id + "\") was found in the code; "
                    + "CircuitBreaker '" + id + "' is applied to " + h.qualifiedMethod() + " as the hint says");
            return true;
        }
        notes.add(h.circuitBreaker().evidence() + ": CircuitBreaker '" + id + "' is not applied to "
                + h.qualifiedMethod() + "; the code creates it only in a way that is not modelled");
        return false;
    }

    private List<Layer> layers(List<Wrap> around, String at, String to) {
        if (around.size() > 1) {
            notes.add(at + ": " + around.size() + " Spring Cloud CircuitBreaker runs wrap this request ("
                    + String.join(", ", around.stream().map(Wrap::create).toList())
                    + "); their nesting is not read, so they are listed in the order found");
        }
        used.addAll(around);
        return around.stream().map(w -> layer(w, at, to)).toList();
    }

    /**
     * Whether hints account for every call site of {@code id} that is not followed. With more such sites than hint
     * entries, which one a hint means is not known, so all of them stay noted.
     */
    private boolean hinted(String id) {
        if (id == null || !hintOnly.containsKey(id)) {
            return false;
        }
        long open = scanned.unread().stream().filter(u -> u.modelled() && id.equals(u.id())).count()
                + scanned.wraps().stream().filter(w -> !used.contains(w) && id.equals(w.id())).count();
        return open <= hintOnly.get(id);
    }

    /** The scanner's notes, then runs that wrap no request that became an edge; not those a hint maps. */
    public List<String> notes() {
        List<String> out = new ArrayList<>(scanned.unread().stream()
                .filter(u -> !u.modelled() || !hinted(u.id())).map(Unread::note).toList());
        out.addAll(notes);
        for (Wrap w : scanned.wraps()) {
            if (!used.contains(w) && !hinted(w.id())) {
                out.add(w.create() + ": CircuitBreaker" + (w.id() == null ? "" : " '" + w.id() + "'") + " wraps "
                        + w.wraps() + ", which makes no request that became an edge; not applied");
            }
        }
        return out;
    }

    private Layer layer(Wrap w, String at, String to) {
        String where = "Spring Cloud CircuitBreaker" + (w.id() == null ? "" : " '" + w.id() + "'") + " (" + w.create()
                + ") wraps " + w.wraps();
        Val<Integer> once = Val.explicit(1, where + ", which runs it once (SpringCloudCircuitBreakerOracleTest)");
        Val<String> name;
        CircuitBreaker breaker;
        Val<Duration> limit;
        Val<CircuitBreaker.Position> position = Val.unknown(where + ": the layer tries once, so both positions count "
                + "the same calls");
        if (w.id() == null) {
            String why = where + ": its id is not a string literal, so its settings are not known";
            name = Val.unknown(why);
            breaker = new CircuitBreaker(name, position, Val.unknown(why), Val.unknown(why), Val.unknown(why),
                    Val.unknown(why), Val.unknown(why));
            limit = Val.unknown(why);
        } else {
            name = Val.explicit(w.id(), w.create());
            Resolved r = breakers.resolve(w.id());
            breaker = new CircuitBreaker(name, position, r.breaker().failureRateThreshold(),
                    r.breaker().slidingWindowType(), r.breaker().slidingWindowSize(),
                    r.breaker().minimumNumberOfCalls(), r.breaker().waitDurationInOpenState());
            limit = r.timeLimit();
            if (limit.isKnown() && !Durations.isUnlimited(limit.value())) {
                notes.add(at + ": the TimeLimiter (" + Durations.format(limit.value()) + ") of " + where
                        + " bounds the request to " + to);
            }
        }
        if (w.fallback() != null) {
            notes.add(w.create() + ": the run of " + where + " has a fallback (" + w.fallback() + "), so a failure "
                    + "there is answered, not passed on; the analysis still counts it as passed on (fail-close)");
        }
        String noRetry = "no retry: " + where;
        RetryPolicy retry = new RetryPolicy(once, limit, Val.unknown(noRetry), Val.unknown(noRetry),
                Val.unknown(noRetry), Val.unknown(noRetry), Val.unknown(noRetry));
        RetryConditions conditions = new RetryConditions(Val.unknown(noRetry), kb.givesUpAs(KB));
        return new Layer(KIND, retry, limit, conditions, breaker);
    }

    /** For tests and notes: the runs found. */
    public List<Wrap> wraps() {
        return scanned.wraps();
    }
}
