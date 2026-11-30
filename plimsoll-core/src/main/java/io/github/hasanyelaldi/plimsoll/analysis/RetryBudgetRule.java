package io.github.hasanyelaldi.plimsoll.analysis;

import io.github.hasanyelaldi.plimsoll.model.Durations;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.RetryPolicy;
import io.github.hasanyelaldi.plimsoll.model.Service;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * PLM-A2a Retry budget exceeds the caller's deadline.
 * {@code W_k = k × perTry + Σ_{j=1..k-1} min(initial × multiplier^(j-1), maxBackoff)}.
 * If {@code W_n > deadline(caller)}: WARN, "k of n tries fit" with k the largest such that {@code W_k ≤ deadline}.
 *
 * <p>Unknown inputs are never guessed. A missing totalAttempts or caller deadline means the rule cannot run (INFO).
 * A missing perTryTimeout alone gives the backoff as a lower bound of the budget: WARN when that already exceeds
 * the deadline, INFO otherwise (#112). A missing initial backoff is taken as zero and a missing multiplier as 1 (it is
 * never below 1), which makes W a lower bound; a missing maxBackoff with a growing backoff is taken as no cap,
 * which makes W an upper bound. The wording says which.
 *
 * <p>An unlimited per-try timeout (ADR 0011) makes every {@code W_k} unlimited: one try that hangs can use the
 * whole deadline, so 0 of n tries fit and the retries never run.
 */
final class RetryBudgetRule {

    static final String ID = "PLM-A2a";

    private RetryBudgetRule() {}

    static List<Finding> evaluate(ServiceGraph graph) {
        List<Finding> findings = new ArrayList<>();
        for (Edge edge : graph.edges()) {
            Service caller = graph.services().get(edge.from());
            for (int i = 0; i < edge.layers().size(); i++) {
                evaluateLayer(edge, graph.location(edge), i, caller, findings);
            }
        }
        return findings;
    }

    private static void evaluateLayer(Edge edge, String where, int index, Service caller, List<Finding> out) {
        Layer layer = edge.layers().get(index);
        RetryPolicy p = layer.retry();
        String name = Attempts.layerName(where, edge, index);
        String prefix = Attempts.layerPrefix(edge, index);

        List<UsedValue> values = new ArrayList<>();
        values.add(UsedValue.of(name + " totalAttempts", p.totalAttempts()));
        values.add(UsedValue.of(name + " perTryTimeout", p.perTryTimeout(), Durations::format));
        values.add(UsedValue.of(name + " backoff", p.initialBackoff(), Durations::format));
        values.add(UsedValue.of(name + " multiplier", p.multiplier()));
        values.add(UsedValue.of(name + " maxBackoff", p.maxBackoff(), Durations::format));
        values.add(UsedValue.of(caller.name() + " deadline", caller.deadline(), Durations::format));

        if (p.totalAttempts().isKnown() && p.totalAttempts().value() <= 1) {
            return;
        }
        List<String> missing = new ArrayList<>();
        require(p.totalAttempts(), name + " totalAttempts", missing);
        require(p.perTryTimeout(), name + " perTryTimeout", missing);
        require(caller.deadline(), caller.name() + " deadline", missing);
        if (missing.equals(List.of(name + " perTryTimeout"))) {
            backoffOnly(p, n(p), caller, where, prefix, name, values, out);
            return;
        }
        if (!missing.isEmpty()) {
            out.add(Attempts.cannotEvaluate(ID, where, prefix, values, missing));
            return;
        }

        int n = n(p);
        String deadlineText = Durations.format(caller.deadline().value());
        if (Durations.isUnlimited(p.perTryTimeout().value())) {
            out.add(new Finding(ID, Severity.WARN, where,
                    prefix + "budget unlimited > deadline " + deadlineText + ", 0 of " + n
                            + " tries fit (no per-try timeout)",
                    values, List.of()));
            return;
        }
        double perTry = p.perTryTimeout().value().toNanos();
        double deadline = caller.deadline().value().toNanos();
        boolean multiplierUnknown = !p.multiplier().isKnown();
        double multiplier = multiplierUnknown ? 1 : p.multiplier().value();
        boolean initialUnknown = !p.initialBackoff().isKnown();
        double initial = initialUnknown ? 0 : p.initialBackoff().value().toNanos();
        boolean lowerBound = initialUnknown || (multiplierUnknown && initial > 0 && n > 2);
        boolean capUnknown = !lowerBound && !p.maxBackoff().isKnown() && multiplier > 1 && n > 2;
        Double cap = p.maxBackoff().isKnown() ? (double) p.maxBackoff().value().toNanos() : null;

        // W_n, and the largest k with W_k <= deadline, in one pass.
        double budget = 0;
        int fit = 0;
        boolean exceeded = false;
        for (int t = 1; t <= n; t++) {
            budget += perTry;
            if (t > 1) {
                double backoff = initial * Math.pow(multiplier, t - 2);
                budget += cap == null ? backoff : Math.min(backoff, cap);
            }
            if (!exceeded && budget <= deadline) {
                fit = t;
            } else {
                exceeded = true;
            }
        }

        String budgetText = Durations.format(toDuration(budget));
        List<String> unknowns = new ArrayList<>();
        if (lowerBound) {
            if (initialUnknown) {
                unknowns.add(name + " backoff");
            }
            if (multiplierUnknown && !initialUnknown) {
                unknowns.add(name + " multiplier");
            }
            if (budget > deadline) {
                out.add(new Finding(ID, Severity.WARN, where,
                        prefix + "budget at least " + budgetText + " > deadline " + deadlineText
                                + ", at most " + fit + " of " + n + " tries fit",
                        values, unknowns));
            } else {
                out.add(new Finding(ID, Severity.INFO, where,
                        prefix + "budget at least " + budgetText + " <= deadline " + deadlineText
                                + "; " + (initialUnknown ? "backoff" : "multiplier") + " UNKNOWN, cannot confirm that "
                                + n + " tries fit",
                        values, unknowns));
            }
        } else if (capUnknown) {
            if (budget > deadline) {
                unknowns.add(name + " maxBackoff");
                out.add(new Finding(ID, Severity.INFO, where,
                        prefix + "budget at most " + budgetText + " > deadline " + deadlineText
                                + " unless maxBackoff caps the backoff; maxBackoff UNKNOWN",
                        values, unknowns));
            }
        } else if (budget > deadline) {
            out.add(new Finding(ID, Severity.WARN, where,
                    prefix + "budget " + budgetText + " > deadline " + deadlineText
                            + ", " + fit + " of " + n + " tries fit",
                    values, unknowns));
        }
    }

    private static int n(RetryPolicy p) {
        return p.totalAttempts().value();
    }

    /**
     * #112: the per-try timeout is unknown, the rest is known. With {@code perTry = 0}, {@code W_k} is the backoff
     * alone, a lower bound of the real budget. If that already exceeds the deadline: WARN, "at most k of n tries fit",
     * with the per-try timeout named as unknown. Otherwise the rule cannot say anything (INFO, as before). The lower
     * bound needs a known initial backoff, and a known maxBackoff when the backoff grows past the first wait; an
     * unknown multiplier is taken as 1 (it is never below 1).
     */
    private static void backoffOnly(RetryPolicy p, int n, Service caller, String where, String prefix, String name,
            List<UsedValue> values, List<Finding> out) {
        boolean multiplierUnknown = !p.multiplier().isKnown();
        double multiplier = multiplierUnknown ? 1 : p.multiplier().value();
        boolean capNeeded = multiplier > 1 && n > 2;
        if (!p.initialBackoff().isKnown() || (capNeeded && !p.maxBackoff().isKnown())) {
            out.add(Attempts.cannotEvaluate(ID, where, prefix, values, List.of(name + " perTryTimeout")));
            return;
        }
        double initial = p.initialBackoff().value().toNanos();
        double cap = capNeeded ? p.maxBackoff().value().toNanos() : Double.MAX_VALUE;
        double deadline = caller.deadline().value().toNanos();
        double budget = 0;
        int fit = 1; // W_1 >= 0 is not bounded from below: one try may always fit
        for (int t = 2; t <= n; t++) {
            budget += Math.min(initial * Math.pow(multiplier, t - 2), cap);
            if (budget <= deadline) {
                fit = t;
            }
        }
        if (budget <= deadline) {
            out.add(Attempts.cannotEvaluate(ID, where, prefix, values, List.of(name + " perTryTimeout")));
            return;
        }
        List<String> unknowns = new ArrayList<>(List.of(name + " perTryTimeout"));
        if (multiplierUnknown && n > 2) {
            unknowns.add(name + " multiplier");
        }
        out.add(new Finding(ID, Severity.WARN, where,
                prefix + "budget at least " + Durations.format(toDuration(budget)) + " (backoff alone) > deadline "
                        + Durations.format(caller.deadline().value()) + ", at most " + fit + " of " + n
                        + " tries fit",
                values, unknowns));
    }

    private static void require(Val<?> val, String name, List<String> missing) {
        if (!val.isKnown()) {
            missing.add(name);
        }
    }

    private static Duration toDuration(double nanos) {
        return Duration.ofNanos(Math.round(Math.min(nanos, 9e18)));
    }
}
