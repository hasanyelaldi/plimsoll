package io.github.hasanyelaldi.plimsoll.analysis;

import io.github.hasanyelaldi.plimsoll.model.ConfigDifference;
import io.github.hasanyelaldi.plimsoll.model.Detection;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.ObservedCall;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import java.util.ArrayList;
import java.util.List;

/** Runs all rules. Pure and deterministic: the same graph and options give the same result. */
public final class Analyzer {

    private Analyzer() {}

    public static AnalysisResult analyze(ServiceGraph graph, AnalysisOptions options) {
        return analyze(graph, options, List.of());
    }

    /** @param detections mechanisms found by the collectors but not modelled (PLM-C1) */
    public static AnalysisResult analyze(ServiceGraph graph, AnalysisOptions options, List<Detection> detections) {
        return analyze(graph, options, detections, List.of());
    }

    /**
     * @param detections  mechanisms found by the collectors but not modelled (PLM-C1)
     * @param differences settings whose effective value differs from the declared one (PLM-C2, ADR 0016)
     */
    public static AnalysisResult analyze(ServiceGraph graph, AnalysisOptions options, List<Detection> detections,
            List<ConfigDifference> differences) {
        return analyze(graph, options, detections, differences, List.of());
    }

    /**
     * @param detections  mechanisms found by the collectors but not modelled (PLM-C1)
     * @param differences settings whose effective value differs from the declared one (PLM-C2, ADR 0016)
     * @param observed    calls seen in traces (PLM-C3, PLM-C4 and the PLM-A1 detail, ADR 0020); never put into the
     *                    graph
     */
    public static AnalysisResult analyze(ServiceGraph graph, AnalysisOptions options, List<Detection> detections,
            List<ConfigDifference> differences, List<ObservedCall> observed) {
        List<Finding> findings = new ArrayList<>();
        ObservedFigures figures = ObservedFigures.of(observed);
        AmplificationRule.Outcome amplification = AmplificationRule.evaluate(graph, options, figures);
        findings.addAll(amplification.findings());
        findings.addAll(RetryBudgetRule.evaluate(graph));
        findings.addAll(AbandonedWorkRule.evaluate(graph));
        findings.addAll(NonIdempotentRetryRule.evaluate(graph));
        findings.addAll(BackoffHygieneRule.evaluate(graph));
        findings.addAll(LayeredRetryRule.evaluate(graph));
        findings.addAll(UncollectedMechanismRule.evaluate(detections));
        findings.addAll(EffectiveConfigRule.evaluate(differences));
        findings.addAll(ObservedCallRule.evaluate(graph, observed));
        findings.addAll(ObservedExcessRule.evaluate(graph, figures, amplification.services()));
        findings.sort(Finding.ORDER);
        return new AnalysisResult(amplification.services(), findings, breakers(graph));
    }

    private static List<BreakerListing> breakers(ServiceGraph graph) {
        List<BreakerListing> out = new ArrayList<>();
        for (Edge e : graph.edges()) {
            for (Layer l : e.layers()) {
                if (l.breaker() != null) {
                    out.add(new BreakerListing(graph.location(e), l.kind(), l.breaker()));
                }
            }
        }
        return out;
    }
}
