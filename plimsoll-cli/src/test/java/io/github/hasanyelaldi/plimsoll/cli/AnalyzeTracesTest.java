package io.github.hasanyelaldi.plimsoll.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code --traces} (ADR 0020): calls in traces are compared with the graph, never put into it. */
class AnalyzeTracesTest {

    private static final String TRACE = "0af7651916cd43dd8448eb211c80319c";

    @TempDir
    Path dir;

    private record Result(int exit, String out, String err) {}

    private static Result run(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int exit = Main.run(args, new PrintWriter(out), new PrintWriter(err));
        return new Result(exit, out.toString(), err.toString());
    }

    private static String span(String service, int id, int parent, int kind) {
        return "{\"resource\":{\"attributes\":[{\"key\":\"service.name\",\"value\":{\"stringValue\":\"" + service
                + "\"}}]},\"scopeSpans\":[{\"spans\":[{\"traceId\":\"" + TRACE + "\",\"spanId\":\"%016x\"".formatted(id)
                + (parent == 0 ? "" : ",\"parentSpanId\":\"%016x\"".formatted(parent)) + ",\"kind\":" + kind
                + "}]}]}";
    }

    private Path checkout() throws IOException {
        return Files.copy(Path.of("..", "examples", "checkout.yaml"), dir.resolve("checkout.yaml"));
    }

    @Test
    void aCallTheGraphDoesNotHaveIsAPlmC3WarningAndTheFileIsInCoverage() throws IOException {
        Path spec = checkout();
        Path traces = Files.writeString(dir.resolve("traces.jsonl"),
                "{\"resourceSpans\":[" + span("orders", 1, 0, 2) + "," + span("orders", 2, 1, 3) + "]}\n"
                        + "{\"resourceSpans\":[" + span("istio-proxy", 3, 2, 2) + "," + span("ledger", 4, 3, 2)
                        + "]}\n");
        Result r = run("analyze", spec.toString(), "--traces", traces.toString());
        assertThat(r.err()).isEmpty();
        assertThat(r.exit()).isEqualTo(AnalyzeCommand.FINDINGS);
        assertThat(r.out()).contains("  WARN   PLM-C3   orders→ledger  1 call in traces, no edge orders→ledger in "
                + "the graph\n          orders→ledger = call [OBSERVED: traces.jsonl:2 (trace " + TRACE
                + ", span 0000000000000004)]\n");
        assertThat(r.out()).contains("""
                  Traces read
                    traces.jsonl: 1 trace, 4 spans; not in the graph: istio-proxy (1 span)

                Notes
                  gateway→orders: in the graph, no call in traces
                  orders→payments: in the graph, no call in traces
                  payments→ledger: in the graph, no call in traces

                Summary: 2 error, 8 warn, 2 info
                """);
        assertThat(r.out()).contains("\n  ledger    ×27\n");
    }

    @Test
    void moreTriesThanTheGraphAllowsIsPlmC4AndA1ShowsWhatWasObserved() throws IOException {
        Path spec = checkout();
        StringBuilder batch = new StringBuilder("{\"resourceSpans\":[").append(span("gateway", 1, 0, 2)).append(',')
                .append(span("gateway", 2, 1, 3));
        for (int id = 3; id <= 6; id++) { // four tries on gateway→orders, which allows 3
            batch.append(',').append(span("orders", id, 2, 2));
        }
        batch.append(',').append(span("orders", 7, 3, 3)).append(',').append(span("payments", 8, 7, 2))
                .append(',').append(span("payments", 9, 8, 3)).append(',').append(span("ledger", 10, 9, 2))
                .append(',').append(span("ledger", 11, 9, 2)).append("]}");
        Path traces = Files.writeString(dir.resolve("traces.json"), batch);

        Result r = run("analyze", spec.toString(), "--traces", traces.toString());
        assertThat(r.err()).isEmpty();
        assertThat(r.out())
                .contains("  ERROR  PLM-A1   ledger  ×27 (orders ×3, payments ×9), limit 10; observed up to ×2\n")
                .contains("  WARN   PLM-C4   gateway→orders  observed 4 tries in one request of gateway, the graph "
                        + "allows 3\n")
                .contains("  WARN   PLM-C4   orders  observed ×4 in one request, PLM-A1 bound ×3\n")
                .contains("Summary: 2 error, 9 warn, 2 info\n")
                .doesNotContain("PLM-C3");
        assertThat(r.out()).contains("\n  ledger    ×27\n");
    }

    @Test
    void theFailOnThresholdCountsC3LikeAnyWarning() throws IOException {
        Path spec = checkout();
        Path traces = Files.writeString(dir.resolve("t.json"),
                "{\"resourceSpans\":[" + span("orders", 2, 0, 3) + "," + span("ledger", 4, 2, 2) + "]}");
        assertThat(run("analyze", spec.toString(), "--traces", traces.toString(), "--max-amp", "100",
                "--fail-on", "WARN").out()).contains("PLM-C3");
    }

    @Test
    void anInvalidTraceFileIsInvalidInput() throws IOException {
        Path spec = checkout();
        Path traces = Files.writeString(dir.resolve("metrics.json"), "{\"resourceMetrics\":[]}");
        Result r = run("analyze", spec.toString(), "--traces", traces.toString());
        assertThat(r.exit()).isEqualTo(AnalyzeCommand.INVALID_INPUT);
        assertThat(r.err()).isEqualTo("error: metrics.json:1: not OTLP JSON traces: no resourceSpans (ADR 0020)\n");
        assertThat(r.out()).isEmpty();
    }
}
