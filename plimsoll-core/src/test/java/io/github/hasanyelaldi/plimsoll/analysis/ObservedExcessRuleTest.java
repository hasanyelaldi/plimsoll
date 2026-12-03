package io.github.hasanyelaldi.plimsoll.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.hasanyelaldi.plimsoll.io.SpecLoader;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.ObservedCall;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import io.github.hasanyelaldi.plimsoll.model.Source;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** PLM-C4 Observed more than the graph allows, and the observed figures in the PLM-A1 detail (ADR 0020). */
class ObservedExcessRuleTest {

    /** L(orders) = 2, L(payments) = 2 × 1 × 2 = 4. */
    private static final String SPEC = """
            services:
              gateway: { entry: true }
              orders: {}
              payments: {}
            edges:
              - { from: gateway, to: orders, layers: [ { kind: generic, totalAttempts: 2 } ] }
              - { from: orders, to: payments, fanout: 2, layers: [ { kind: generic, totalAttempts: 1 } ] }
            """;
    private static final ServiceGraph GRAPH = SpecLoader.parse(SPEC, "spec.yaml");

    private static ObservedCall call(String from, String to, String trace, String span, String request,
            String entry) {
        return new ObservedCall(from, to, null, trace, span, ObservedCall.evidence("t.json", span.length(), trace,
                span), request, entry);
    }

    private static AnalysisResult analyze(ServiceGraph graph, AnalysisOptions options, List<ObservedCall> calls) {
        return Analyzer.analyze(graph, options, List.of(), List.of(), calls);
    }

    private static List<Finding> c4(ServiceGraph graph, List<ObservedCall> calls) {
        return Specs.findings(analyze(graph, AnalysisOptions.defaults(), calls), "PLM-C4");
    }

    /** {@code n} tries of gateway→orders in request {@code r} of trace {@code t}. */
    private static List<ObservedCall> tries(String t, String r, int n) {
        List<ObservedCall> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(call("gateway", "orders", t, r + "-s" + i, r, r));
        }
        return out;
    }

    private static ServiceGraph withUnknownFanout(ServiceGraph g) {
        List<Edge> edges = new ArrayList<>();
        for (Edge e : g.edges()) {
            edges.add(e.from().equals("orders") ? new Edge(e.from(), e.to(), e.operation(), e.idempotent(),
                    Val.unknown("no hint"), e.layers(), e.choice()) : e);
        }
        return new ServiceGraph(g.services(), edges);
    }

    @Test
    void moreTriesInOneRequestThanTheEdgeAllowsAndMoreCallsThanTheBoundAreWarnings() {
        List<Finding> f = c4(GRAPH, tries("t1", "r1", 3));
        assertThat(f).extracting(Finding::location, Finding::severity, Finding::detail).containsExactly(
                org.assertj.core.groups.Tuple.tuple("gateway→orders", Severity.WARN,
                        "observed 3 tries in one request of gateway, the graph allows 2"),
                org.assertj.core.groups.Tuple.tuple("orders", Severity.WARN,
                        "observed ×3 in one request, PLM-A1 bound ×2"));
        assertThat(f.get(0).values()).extracting(UsedValue::name, UsedValue::display, UsedValue::source)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("gateway→orders tries in one request of gateway", "3",
                                Source.OBSERVED),
                        org.assertj.core.groups.Tuple.tuple("gateway→orders layer 1 (generic) totalAttempts", "2",
                                Source.EXPLICIT),
                        org.assertj.core.groups.Tuple.tuple("gateway→orders fanout", "1", Source.EXPLICIT));
        assertThat(f.get(0).values().get(0).evidence()).isEqualTo("t.json:5 (trace t1, span r1-s0)");
        assertThat(f.get(1).values()).containsExactly(new UsedValue("orders calls in one request", "3",
                Source.OBSERVED, "t.json:5 (trace t1, span r1-s0)"));
    }

    @Test
    void triesInDifferentRequestsAreNotAdded() {
        List<ObservedCall> calls = new ArrayList<>(tries("t1", "r1", 2));
        calls.addAll(tries("t1", "r2", 2));
        calls.addAll(tries("t2", "r1", 2));
        assertThat(c4(GRAPH, calls)).isEmpty();
    }

    @Test
    void theFigureIsTheMostOverTheRequestsWithTheFirstSuchRequestAsEvidence() {
        List<ObservedCall> calls = new ArrayList<>(tries("t2", "r9", 3));
        calls.addAll(tries("t1", "r5", 1));
        calls.addAll(tries("t1", "r7", 3));
        Finding f = c4(GRAPH, calls).get(0);
        assertThat(f.detail()).startsWith("observed 3 tries");
        assertThat(f.values().get(0).evidence()).isEqualTo("t.json:5 (trace t1, span r7-s0)");
    }

    @Test
    void anUnknownFanoutOrAttemptCountLeavesNothingToCompare() {
        List<ObservedCall> calls = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            calls.add(call("orders", "payments", "t1", "p" + i, "o1", "g1"));
        }
        assertThat(c4(GRAPH, calls)).extracting(Finding::location).containsExactly("orders→payments", "payments");
        assertThat(c4(withUnknownFanout(GRAPH), calls)).isEmpty();
    }

    @Test
    void edgesOfOneChoiceAllowTheMostOfThem() {
        ServiceGraph g = SpecLoader.parse("""
                services:
                  gw: { entry: true }
                  a: {}
                edges:
                  - { from: gw, to: a, operation: GET /x, choice: routes, layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: gw, to: a, operation: GET /y, choice: routes, layers: [ { kind: generic, totalAttempts: 2 } ] }
                """, "spec.yaml");
        List<ObservedCall> three = new ArrayList<>();
        List<ObservedCall> four = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            (i < 3 ? three : four).add(call("gw", "a", "t1", "s" + i, "r1", "r1"));
            if (i < 3) {
                four.add(call("gw", "a", "t1", "s" + i, "r1", "r1"));
            }
        }
        assertThat(c4(g, three)).isEmpty();
        assertThat(c4(g, four)).extracting(Finding::detail).contains(
                "observed 4 tries in one request of gw, the graph allows 3");
    }

    @Test
    void callsWithoutARequestCountAsRequestsOfTheirOwn() {
        List<ObservedCall> calls = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            calls.add(new ObservedCall("gateway", "orders", null, "t1", "s" + i, "t.json:1 (trace t1, span s" + i + ")"));
        }
        assertThat(c4(GRAPH, calls)).isEmpty();
    }

    @Test
    void theA1DetailAddsTheObservedFiguresAndKeepsItsBound() {
        List<ObservedCall> calls = List.of(
                call("gateway", "orders", "t1", "o1", "g1", "g1"),
                call("orders", "payments", "t1", "p1", "o1", "g1"),
                call("orders", "payments", "t1", "p2", "o1", "g1"),
                call("orders", "payments", "t1", "p3", "o1", "g1"));
        AnalysisOptions limit3 = new AnalysisOptions(3);
        Finding a1 = Specs.findings(analyze(GRAPH, limit3, calls), "PLM-A1").get(0);
        assertThat(a1.detail()).isEqualTo("×4 (orders ×2), limit 3; observed up to ×3");
        assertThat(a1.values()).last().isEqualTo(new UsedValue("payments calls in one request", "3", Source.OBSERVED,
                "t.json:2 (trace t1, span p1)"));

        Finding unknown = Specs.findings(analyze(withUnknownFanout(GRAPH), limit3, calls), "PLM-A1").get(0);
        assertThat(unknown.severity()).isEqualTo(Severity.INFO);
        assertThat(unknown.detail()).isEqualTo("at least ×2 (orders ×2), limit 3; observed up to ×3; observed up to 3 tries per "
                + "request on orders→payments; the real value may be higher");
        assertThat(unknown.unknowns()).containsExactly("orders→payments fanout");
    }

    @Test
    void withoutTracesTheResultIsUnchanged() {
        AnalysisOptions limit3 = new AnalysisOptions(3);
        assertThat(analyze(GRAPH, limit3, List.of())).isEqualTo(Analyzer.analyze(GRAPH, limit3));
        assertThat(analyze(GRAPH, limit3, tries("t1", "r1", 2)).amplification())
                .isEqualTo(Analyzer.analyze(GRAPH, limit3).amplification());
    }
}
