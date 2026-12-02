package io.github.hasanyelaldi.plimsoll.analysis;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.hasanyelaldi.plimsoll.io.SpecLoader;
import io.github.hasanyelaldi.plimsoll.model.ObservedCall;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import io.github.hasanyelaldi.plimsoll.model.Source;
import java.util.List;
import org.junit.jupiter.api.Test;

/** PLM-C3 Observed call not in the graph (ADR 0020). */
class ObservedCallRuleTest {

    private static final String SPEC = """
            services:
              gateway: { entry: true }
              orders: {}
              payments: {}
              ledger: {}
            edges:
              - { from: gateway, to: orders, operation: GET /orders, layers: [ { kind: generic, totalAttempts: 1 } ] }
              - { from: gateway, to: orders, operation: POST /orders, layers: [ { kind: generic, totalAttempts: 1 } ] }
              - { from: orders, to: payments, layers: [ { kind: generic, totalAttempts: 1 } ] }
            """;
    private static final ServiceGraph GRAPH = SpecLoader.parse(SPEC, "spec.yaml");

    private static ObservedCall call(String from, String to, String operation, String trace, String span, int line) {
        return new ObservedCall(from, to, operation, trace, span,
                ObservedCall.evidence("traces.json", line, trace, span));
    }

    private static List<Finding> c3(List<ObservedCall> calls) {
        AnalysisResult r = Analyzer.analyze(GRAPH, AnalysisOptions.defaults(), List.of(), List.of(), calls);
        return Specs.findings(r, "PLM-C3");
    }

    @Test
    void aCallWithNoEdgeIsAWarningWithItsSpan() {
        List<Finding> f = c3(List.of(call("orders", "ledger", "POST /entries", "t1", "s1", 12)));
        assertThat(f).singleElement().satisfies(x -> {
            assertThat(x.severity()).isEqualTo(Severity.WARN);
            assertThat(x.location()).isEqualTo("orders→ledger");
            assertThat(x.detail()).isEqualTo("1 call in traces, no edge orders→ledger in the graph");
            assertThat(x.dependsOnUnknown()).isFalse();
            assertThat(x.values()).containsExactly(new UsedValue("orders→ledger", "POST /entries", Source.OBSERVED,
                    "traces.json:12 (trace t1, span s1)"));
        });
    }

    @Test
    void anEdgeOfTheSamePairCoversEveryOperation() {
        assertThat(c3(List.of(call("gateway", "orders", "DELETE /orders/{id}", "t1", "s1", 3),
                call("orders", "payments", null, "t1", "s2", 4)))).isEmpty();
    }

    @Test
    void manyCallsGiveOneFindingWithTheCountAndTheFirstThreeSpans() {
        List<Finding> f = c3(List.of(
                call("payments", "orders", null, "t2", "s9", 40),
                call("payments", "orders", null, "t1", "s5", 30),
                call("payments", "orders", null, "t1", "s4", 20),
                call("payments", "orders", null, "t3", "s1", 50),
                call("ledger", "gateway", "GET /", "t1", "s7", 10)));
        assertThat(f).extracting(Finding::location).containsExactly("ledger→gateway", "payments→orders");
        Finding p = f.get(1);
        assertThat(p.detail()).isEqualTo("4 calls in traces, no edge payments→orders in the graph");
        assertThat(p.values()).extracting(UsedValue::display).containsOnly("call");
        assertThat(p.values()).extracting(UsedValue::evidence).containsExactly(
                "traces.json:20 (trace t1, span s4)", "traces.json:30 (trace t1, span s5)",
                "traces.json:40 (trace t2, span s9)");
    }

    @Test
    void theSameCallGivenTwiceCountsOnce() {
        ObservedCall c = call("orders", "ledger", null, "t1", "s1", 12);
        assertThat(c3(List.of(c, c)).get(0).detail()).startsWith("1 call in traces");
    }

    @Test
    void withoutTracesTheResultIsUnchanged() {
        AnalysisResult without = Analyzer.analyze(GRAPH, AnalysisOptions.defaults());
        AnalysisResult with = Analyzer.analyze(GRAPH, AnalysisOptions.defaults(), List.of(), List.of(), List.of());
        assertThat(with.findings()).isEqualTo(without.findings());
        assertThat(c3(List.of())).isEmpty();
    }

    @Test
    void anObservedCallChangesNoOtherFinding() {
        List<ObservedCall> calls = List.of(call("orders", "ledger", null, "t1", "s1", 12));
        AnalysisResult with = Analyzer.analyze(GRAPH, AnalysisOptions.defaults(), List.of(), List.of(), calls);
        AnalysisResult without = Analyzer.analyze(GRAPH, AnalysisOptions.defaults());
        assertThat(with.amplification()).isEqualTo(without.amplification());
        assertThat(with.findings().stream().filter(f -> !f.ruleId().equals("PLM-C3")).toList())
                .isEqualTo(without.findings());
    }
}
