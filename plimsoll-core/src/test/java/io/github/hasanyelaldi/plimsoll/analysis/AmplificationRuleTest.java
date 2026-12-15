package io.github.hasanyelaldi.plimsoll.analysis;

import static io.github.hasanyelaldi.plimsoll.analysis.Specs.analyze;
import static io.github.hasanyelaldi.plimsoll.analysis.Specs.findings;
import static io.github.hasanyelaldi.plimsoll.analysis.Specs.load;
import static org.assertj.core.api.Assertions.assertThat;

import static org.assertj.core.api.Assertions.tuple;

import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.RetryPolicy;
import io.github.hasanyelaldi.plimsoll.model.Service;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AmplificationRuleTest {

    private static BigInteger n(long v) {
        return BigInteger.valueOf(v);
    }

    @Test
    void singleEdgeAmplifiesByItsAttempts() {
        AnalysisResult r = analyze(Specs.chain(3));
        assertThat(load(r, "s0")).isEqualTo(n(1));
        assertThat(load(r, "s1")).isEqualTo(n(3));
        assertThat(findings(r, "PLM-A1")).isEmpty(); // 3 <= default limit 10
    }

    @Test
    void threeHopChainIs27AndExplainsItself() {
        AnalysisResult r = analyze("""
                services:
                  gateway: { entry: true }
                  orders: {}
                  payments: {}
                  ledger: {}
                edges:
                  - { from: gateway, to: orders, layers: [ { kind: resilience4j, maxAttempts: 3 } ] }
                  - { from: orders, to: payments, layers: [ { kind: istio, attempts: 2 } ] }
                  - { from: payments, to: ledger, layers: [ { kind: resilience4j, maxAttempts: 3 } ] }
                """);
        assertThat(load(r, "ledger")).isEqualTo(n(27));
        Finding f = findings(r, "PLM-A1").get(0);
        assertThat(f.severity()).isEqualTo(Severity.ERROR);
        assertThat(f.location()).isEqualTo("ledger");
        assertThat(f.detail()).isEqualTo("×27 (orders ×3, payments ×9), limit 10");
        assertThat(f.values()).extracting(UsedValue::name).containsExactly(
                "gateway→orders layer 1 (resilience4j) totalAttempts",
                "orders→payments layer 1 (istio) totalAttempts",
                "payments→ledger layer 1 (resilience4j) totalAttempts");
        assertThat(f.values()).extracting(UsedValue::evidence).contains("spec.yaml:8 (attempts 2 + 1)");
        assertThat(f.unknowns()).isEmpty();
        assertThat(findings(r, "PLM-A1")).hasSize(1); // payments is x9 <= 10
    }

    @Test
    void istioAttemptsTwoMeansThreeTotal() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: istio, attempts: 2 } ] }
                """);
        assertThat(load(r, "b")).isEqualTo(n(3));
    }

    @Test
    void resilience4jThreeTimesIstioThreeOnOneEdgeIsTwelve() {
        // Istio attempts: 3 means 3 retries = 4 total; 3 x 4 = 12.
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {} }
                edges:
                  - from: a
                    to: b
                    layers:
                      - { kind: resilience4j, maxAttempts: 3 }
                      - { kind: istio, attempts: 3 }
                """);
        assertThat(load(r, "b")).isEqualTo(n(12));
        Finding f = findings(r, "PLM-A1").get(0);
        assertThat(f.detail()).isEqualTo("×12, limit 10");
        assertThat(f.values()).hasSize(2);
    }

    @Test
    void diamondSumsBothPaths() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {}, c: {}, d: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: a, to: c, layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: b, to: d, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: c, to: d, layers: [ { kind: generic, totalAttempts: 4 } ] }
                """, new AnalysisOptions(5));
        assertThat(load(r, "d")).isEqualTo(n(2 * 2 + 3 * 4));
        assertThat(findings(r, "PLM-A1")).extracting(Finding::location).containsExactly("d");
        assertThat(findings(r, "PLM-A1").get(0).detail()).isEqualTo("×16 (b ×2, c ×3), limit 5");
        assertThat(findings(r, "PLM-A1").get(0).values()).hasSize(4);
    }

    @Test
    void fanoutAndParallelEdgesMultiplyAndSum() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {}, c: {} }
                edges:
                  - { from: a, to: b, fanout: 4, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: a, to: b, operation: other, layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: b, to: c, fanout: 2, layers: [] }
                """);
        assertThat(load(r, "b")).isEqualTo(n(8 + 3));
        assertThat(load(r, "c")).isEqualTo(n(22));
        Finding f = findings(r, "PLM-A1").stream().filter(x -> x.location().equals("c")).findFirst().orElseThrow();
        assertThat(f.values()).filteredOn(v -> v.name().endsWith("fanout"))
                .extracting(UsedValue::name, UsedValue::display, UsedValue::evidence)
                .containsExactly(tuple("a→b fanout", "4", "spec.yaml:3"), tuple("b→c fanout", "2", "spec.yaml:5"));
    }

    @Test
    void unknownFanoutCountsAsOneAndIsTagged() {
        RetryPolicy retry = new RetryPolicy(Val.explicit(3, "t:1"), Val.unknown("absent"), Val.unknown("absent"),
                Val.unknown("absent"), Val.unknown("absent"), Val.unknown("absent"), Val.unknown("absent"));
        Layer three = new Layer("generic", retry, Val.unknown("absent"));
        ServiceGraph graph = new ServiceGraph(
                Map.of("a", new Service("a", Val.unknown("absent"), true),
                        "b", new Service("b", Val.unknown("absent"), false),
                        "c", new Service("c", Val.unknown("absent"), false)),
                List.of(new Edge("a", "b", "op", Val.unknown("absent"), Val.unknown("'fanout' absent (hint:3)"), List.of(three)),
                        new Edge("b", "c", "op", Val.unknown("absent"), Val.explicit(1, "hint:5"), List.of(three))));
        AnalysisResult r = Analyzer.analyze(graph, AnalysisOptions.defaults());
        assertThat(load(r, "c")).isEqualTo(n(9));
        assertThat(r.amplification().get(2).unknowns()).containsExactly("a→b fanout");
        Finding f = findings(r, "PLM-A1").stream().filter(x -> x.location().equals("c")).findFirst().orElseThrow();
        assertThat(f.severity()).isEqualTo(Severity.INFO);
        assertThat(f.detail()).startsWith("at least ×9");
        assertThat(f.unknowns()).containsExactly("a→b fanout");
        assertThat(f.values()).extracting(UsedValue::name, UsedValue::display)
                .contains(tuple("a→b fanout", "UNKNOWN"));
    }

    @Test
    void cycleIsUnboundedAndTerminates() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {}, c: {}, d: {}, side: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: b, to: c, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: c, to: b, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: c, to: d, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: a, to: side, layers: [ { kind: generic, totalAttempts: 2 } ] }
                """);
        assertThat(r.amplification()).filteredOn(ServiceAmplification::unbounded)
                .extracting(ServiceAmplification::service).containsExactly("b", "c", "d");
        assertThat(load(r, "a")).isEqualTo(n(1));
        assertThat(load(r, "side")).isEqualTo(n(2));
        Finding f = findings(r, "PLM-A1").get(0);
        assertThat(f.severity()).isEqualTo(Severity.ERROR);
        assertThat(f.location()).isEqualTo("b, c");
        assertThat(f.detail()).startsWith("UNBOUNDED: b, c call each other in a cycle, reachable from a");
        assertThat(f.detail()).endsWith("also unbounded: d");
        assertThat(findings(r, "PLM-A1")).hasSize(1);
    }

    @Test
    void selfLoopIsUnbounded() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {} }
                edges:
                  - { from: a, to: b, layers: [] }
                  - { from: b, to: b, layers: [] }
                """);
        assertThat(findings(r, "PLM-A1").get(0).detail()).startsWith("UNBOUNDED: b calls itself");
    }

    @Test
    void cycleNotReachableFromAnEntryIsIgnored() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {}, x: {}, y: {} }
                edges:
                  - { from: a, to: b, layers: [] }
                  - { from: x, to: y, layers: [] }
                  - { from: y, to: x, layers: [] }
                """);
        assertThat(findings(r, "PLM-A1")).isEmpty();
        assertThat(r.amplification()).extracting(ServiceAmplification::service).containsExactly("a", "b");
    }

    @Test
    void limitIsConfigurableAndStrict() {
        String spec = Specs.chain(3); // s1 = x3
        assertThat(findings(analyze(spec, new AnalysisOptions(3)), "PLM-A1")).isEmpty();
        assertThat(findings(analyze(spec, new AnalysisOptions(2)), "PLM-A1")).hasSize(1);
    }

    @Test
    void severalEntriesReportTheWorstOne() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, z: { entry: true }, b: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: z, to: b, layers: [ { kind: generic, totalAttempts: 5 } ] }
                """);
        assertThat(load(r, "b")).isEqualTo(n(5));
        assertThat(r.amplification().get(1).entry()).isEqualTo("z");
    }

    @Test
    void unknownAttemptsGiveALowerBoundAndAreNamed() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {}, c: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: b, to: c, layers: [ { kind: generic } ] }
                """);
        assertThat(load(r, "c")).isEqualTo(n(3));
        assertThat(r.amplification().get(2).unknowns()).containsExactly("b→c layer 1 (generic) totalAttempts");
        Finding f = findings(r, "PLM-A1").stream().filter(x -> x.location().equals("c")).findFirst().orElseThrow();
        assertThat(f.severity()).isEqualTo(Severity.INFO);
        assertThat(f.detail()).startsWith("at least ×3");
        assertThat(f.dependsOnUnknown()).isTrue();
        assertThat(f.values()).anySatisfy(v -> assertThat(v.display()).isEqualTo("UNKNOWN"));
    }

    @Test
    void lowerBoundAboveTheLimitIsStillAnError() {
        AnalysisResult r = analyze("""
                services: { a: { entry: true }, b: {}, c: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 20 } ] }
                  - { from: b, to: c, layers: [ { kind: generic } ] }
                """);
        Finding f = findings(r, "PLM-A1").stream().filter(x -> x.location().equals("c")).findFirst().orElseThrow();
        assertThat(f.severity()).isEqualTo(Severity.ERROR);
        assertThat(f.detail()).startsWith("at least ×20");
        assertThat(f.unknowns()).containsExactly("b→c layer 1 (generic) totalAttempts");
    }

    // ---- alternatives of one routing decision (ADR 0012) -------------------

    @Test
    void routesOfOneChoiceToOneCalleeTakeTheMaxNotTheSum() {
        AnalysisResult r = analyze("""
                services:
                  gw: { entry: true }
                  auth: {}
                edges:
                  - { from: gw, to: auth, operation: /auth/**, choice: routes, layers: [ { kind: istio, attempts: 2 } ] }
                  - { from: gw, to: auth, operation: /users/**, choice: routes, layers: [ { kind: istio, attempts: 2 } ] }
                """, new AnalysisOptions(2));
        assertThat(load(r, "auth")).isEqualTo(n(3));
        Finding f = findings(r, "PLM-A1").get(0);
        assertThat(f.detail()).isEqualTo("×3, limit 2; max over 2 alternatives of routes");
        assertThat(f.values()).extracting(UsedValue::name).contains("gw→auth (/auth/**) choice",
                "gw→auth (/users/**) choice");
        assertThat(f.values()).filteredOn(v -> v.name().equals("gw→auth (/auth/**) choice")).first()
                .satisfies(v -> assertThat(v.evidence()).isEqualTo("spec.yaml:5"));
    }

    @Test
    void eachServiceGetsItsWorstAlternativeAndOtherEdgesStillAdd() {
        // per request to gw: route a (x3) or route b (x2) then b->a (x2) = 4; plus the free edge gw->a x1
        AnalysisResult r = analyze("""
                services:
                  gw: { entry: true }
                  a: {}
                  b: {}
                edges:
                  - { from: gw, to: a, choice: routes, layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: gw, to: b, choice: routes, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: b, to: a, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: gw, to: a, operation: audit }
                """, new AnalysisOptions(4));
        assertThat(load(r, "a")).isEqualTo(n(5));
        assertThat(load(r, "b")).isEqualTo(n(2));
        assertThat(findings(r, "PLM-A1")).singleElement().extracting(Finding::detail)
                .isEqualTo("×5 (b ×2), limit 4; max over 2 alternatives of routes");
    }

    @Test
    void choicesAreKeyedByTheCallerSoTheSameNameElsewhereIsAnotherDecision() {
        AnalysisResult r = analyze("""
                services:
                  gw: { entry: true }
                  x: {}
                  y: {}
                edges:
                  - { from: gw, to: x, choice: r, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: gw, to: y, choice: r, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: x, to: y, choice: r, layers: [ { kind: generic, totalAttempts: 3 } ] }
                """);
        // y: route x then x->y (2 x 3 = 6) beats route y (2)
        assertThat(load(r, "y")).isEqualTo(n(6));
        assertThat(load(r, "x")).isEqualTo(n(2));
    }

    @Test
    void anUnknownAlternativeThatIsNotTakenStillMakesTheMaxALowerBound() {
        AnalysisResult r = analyze("""
                services:
                  gw: { entry: true }
                  a: {}
                edges:
                  - { from: gw, to: a, choice: routes, layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: gw, to: a, operation: other, choice: routes, layers: [ { kind: generic } ] }
                """);
        assertThat(load(r, "a")).isEqualTo(n(3));
        assertThat(findings(r, "PLM-A1")).singleElement().satisfies(f -> {
            assertThat(f.severity()).isEqualTo(Severity.INFO);
            assertThat(f.detail()).startsWith("at least ×3, limit 10; max over 2 alternatives of routes");
            assertThat(f.unknowns()).containsExactly("gw→a (other) layer 1 (generic) totalAttempts");
        });
    }

    // ---- alternatives of several edges (ADR 0022) ----------------------------

    @Test
    void callsOfDifferentHandlersAreAlternativesNotASum() {
        AnalysisResult r = analyze("""
                services:
                  gw: { entry: true }
                  tp: {}
                  rp: {}
                edges:
                  - { from: gw, to: tp }
                  - { from: tp, to: rp, operation: a, choice: requests of tp, alternatives: [cheapest], layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: tp, to: rp, operation: b, choice: requests of tp, alternatives: [quickest], layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: tp, to: rp, operation: c, choice: requests of tp, alternatives: [minStation], layers: [ { kind: generic, totalAttempts: 3 } ] }
                """, new AnalysisOptions(2));
        assertThat(load(r, "rp")).isEqualTo(n(3));
        Finding f = findings(r, "PLM-A1").get(0);
        assertThat(f.detail()).isEqualTo("×3 (tp ×1), limit 2; max over 3 alternatives of requests of tp (cheapest)");
        assertThat(f.values()).filteredOn(v -> v.name().equals("tp→rp (a) alternatives")).singleElement()
                .satisfies(v -> {
                    assertThat(v.display()).contains("cheapest");
                    assertThat(v.evidence()).isEqualTo("spec.yaml:7");
                });
    }

    @Test
    void theEdgesOfOneAlternativeAddUpAndTheLargestAlternativeIsNamed() {
        // handler a calls rp twice (2 + 2 = 4), handler b once (3): one request runs one handler, so 4
        AnalysisResult r = analyze("""
                services:
                  tp: { entry: true }
                  rp: {}
                edges:
                  - { from: tp, to: rp, operation: z, choice: requests, alternatives: [b], layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: tp, to: rp, operation: x, choice: requests, alternatives: [a], layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: tp, to: rp, operation: y, choice: requests, alternatives: [a], layers: [ { kind: generic, totalAttempts: 2 } ] }
                """, new AnalysisOptions(3));
        assertThat(load(r, "rp")).isEqualTo(n(4));
        assertThat(findings(r, "PLM-A1")).singleElement().extracting(Finding::detail)
                .isEqualTo("×4, limit 3; max over 2 alternatives of requests (a)");
    }

    @Test
    void anEdgeInSeveralAlternativesCountsInEach() {
        // a = shared (2) + x (1) = 3; b = shared (2) + y (3) = 5
        AnalysisResult r = analyze("""
                services:
                  s: { entry: true }
                  t: {}
                edges:
                  - { from: s, to: t, operation: shared, choice: requests, alternatives: [a, b], layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: s, to: t, operation: x, choice: requests, alternatives: [a] }
                  - { from: s, to: t, operation: y, choice: requests, alternatives: [b], layers: [ { kind: generic, totalAttempts: 3 } ] }
                """, new AnalysisOptions(4));
        assertThat(load(r, "t")).isEqualTo(n(5));
        assertThat(findings(r, "PLM-A1")).singleElement().extracting(Finding::detail)
                .isEqualTo("×5, limit 4; max over 2 alternatives of requests (b)");
    }

    @Test
    void anEdgeWithoutAlternativesIsAnAlternativeOfItsOwnNextToNamedOnes() {
        // the route alone (×5) beats the handler's two calls (2 + 2): the winner has no name
        AnalysisResult r = analyze("""
                services:
                  gw: { entry: true }
                  c: {}
                edges:
                  - { from: gw, to: c, operation: route, choice: requests of gw, layers: [ { kind: generic, totalAttempts: 5 } ] }
                  - { from: gw, to: c, operation: x, choice: requests of gw, alternatives: [details], layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: gw, to: c, operation: y, choice: requests of gw, alternatives: [details], layers: [ { kind: generic, totalAttempts: 2 } ] }
                """, new AnalysisOptions(4));
        assertThat(load(r, "c")).isEqualTo(n(5));
        assertThat(findings(r, "PLM-A1")).singleElement().extracting(Finding::detail)
                .isEqualTo("×5, limit 4; max over 2 alternatives of requests of gw");
    }

    @Test
    void contributorsFollowTheChosenAlternativeOnly() {
        // handler a: tp->x (x3) then x->rp; handler b: tp->rp (x2). For rp: a gives 3, b gives 2.
        AnalysisResult r = analyze("""
                services:
                  tp: { entry: true }
                  x: {}
                  rp: {}
                edges:
                  - { from: tp, to: rp, choice: requests, alternatives: [b], layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: tp, to: x, choice: requests, alternatives: [a], layers: [ { kind: generic, totalAttempts: 3 } ] }
                  - { from: x, to: rp }
                """, new AnalysisOptions(2));
        assertThat(load(r, "rp")).isEqualTo(n(3));
        assertThat(findings(r, "PLM-A1")).filteredOn(f -> f.location().equals("rp")).singleElement()
                .extracting(Finding::detail).isEqualTo("×3 (x ×3), limit 2; max over 2 alternatives of requests (a)");
    }

    // ---- per failure class (ADR 0014) ----------------------------------------

    private static Finding a1(String yaml) {
        List<Finding> f = findings(analyze(yaml), "PLM-A1");
        assertThat(f).hasSize(1);
        return f.get(0);
    }

    @Test
    void perClassFiguresWhenEveryLayerIntoTheServiceHasKnownConditions() {
        // the edge into c retries only not-sent; above b the class is unknown, so a→b keeps its 5 tries
        Finding f = a1("""
                services: { a: { entry: true }, b: {}, c: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: resilience4j, maxAttempts: 5 } ] }
                  - { from: b, to: c, layers: [ { kind: generic, totalAttempts: 3, retryOn: [not-sent] } ] }
                """);
        assertThat(f.severity()).isEqualTo(Severity.ERROR);
        assertThat(f.detail()).isEqualTo(
                "×15 (b ×5), limit 10; by failure class at c: ×15 for not-sent, ×5 for any other class");
        assertThat(f.values()).extracting(UsedValue::name).contains("b→c layer 1 (generic) retried");
    }

    @Test
    void classesWithTheSameFigureAreGrouped() {
        Finding f = a1("""
                services: { a: { entry: true }, b: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 4, retryOn: [503] },
                                                { kind: generic, totalAttempts: 3, retryOn: [not-sent, reset] } ] }
                """);
        assertThat(f.detail()).isEqualTo("×12, limit 10; by failure class at b: ×3 for not-sent or reset, "
                + "×4 for status-503, ×1 for any other class");
    }

    @Test
    void noPerClassFiguresWithAnUnknownConditionIntoTheService() {
        Finding f = a1("""
                services: { a: { entry: true }, b: {}, c: {} }
                edges:
                  - { from: a, to: c, layers: [ { kind: generic, totalAttempts: 11, retryOn: [not-sent] } ] }
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 1 } ] }
                  - { from: b, to: c, layers: [ { kind: generic, totalAttempts: 2 } ] }
                """);
        assertThat(f.detail()).isEqualTo("×13 (b ×1), limit 10");
        assertThat(f.values()).extracting(UsedValue::name).noneMatch(n -> n.endsWith("retried"));
    }

    @Test
    void noPerClassFiguresWhenNoClassIsBelowTheBound() {
        Finding f = a1("""
                services: { a: { entry: true }, b: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 11, retryOn: [not-sent, reset, timeout,
                      status-500, status-502, status-503, status-504, status-5xx-other, 409, 429, 400] } ] }
                """);
        assertThat(f.detail()).isEqualTo("×11, limit 10");
    }

    @Test
    void perClassFiguresFollowAlternatives() {
        // two routes to b are alternatives: the bound takes the worse one, and so does each class
        Finding f = a1("""
                services: { gw: { entry: true }, b: {} }
                edges:
                  - { from: gw, to: b, operation: x, choice: routes, layers: [ { kind: generic, totalAttempts: 11, retryOn: [not-sent] } ] }
                  - { from: gw, to: b, operation: y, choice: routes, layers: [ { kind: generic, totalAttempts: 2, retryOn: [reset] } ] }
                """);
        assertThat(f.detail()).isEqualTo("×11, limit 10; max over 2 alternatives of routes; "
                + "by failure class at b: ×11 for not-sent, ×2 for reset, ×1 for any other class");
    }

    @Test
    void theSeverityStaysOnTheBound() {
        Finding f = a1("""
                services: { a: { entry: true }, b: {} }
                edges:
                  - { from: a, to: b, layers: [ { kind: generic, totalAttempts: 11, retryOn: [] } ] }
                """);
        assertThat(f.severity()).isEqualTo(Severity.ERROR);
        assertThat(f.detail()).isEqualTo("×11, limit 10; by failure class at b: ×1 for every class");
    }

    /** ADR 0019: an external callee counts against the same limit, and the detail says it is external. */
    @Test
    void anExternalCalleeIsCountedAgainstTheLimit() {
        AnalysisResult r = analyze("""
                services: { gw: { entry: true }, ai: {}, llm: { external: true } }
                edges:
                  - { from: gw, to: ai, layers: [ { kind: generic, totalAttempts: 2 } ] }
                  - { from: ai, to: llm, layers: [ { kind: generic, totalAttempts: 11 } ] }
                """);
        assertThat(load(r, "llm")).isEqualTo(BigInteger.valueOf(22));
        assertThat(findings(r, "PLM-A1")).filteredOn(f -> f.location().equals("llm")).singleElement()
                .satisfies(f -> {
                    assertThat(f.severity()).isEqualTo(Severity.ERROR);
                    assertThat(f.detail()).isEqualTo("×22 (ai ×2), limit 10; external callee");
                });
    }
}
