package io.github.hasanyelaldi.plimsoll.collect.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.io.SpecLoader;
import io.github.hasanyelaldi.plimsoll.model.ObservedCall;
import io.github.hasanyelaldi.plimsoll.model.ServiceGraph;
import io.github.hasanyelaldi.plimsoll.report.Coverage.TraceFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ADR 0020: calls between services of the graph, with proxies passed through. */
class TraceCallsTest {

    private static final int SERVER = OtlpSpans.KIND_SERVER;
    private static final int CLIENT = OtlpSpans.KIND_CLIENT;

    private static final ServiceGraph GRAPH = SpecLoader.parse("""
            services:
              gateway: { entry: true }
              orders: {}
              payments: {}
            edges:
              - { from: gateway, to: orders, layers: [ { kind: generic, totalAttempts: 1 } ] }
              - { from: orders, to: payments, layers: [ { kind: generic, totalAttempts: 1 } ] }
            """, "spec.yaml");

    @TempDir
    Path dir;

    private static TraceCalls.Result extract(Otlp... batches) {
        StringBuilder json = new StringBuilder();
        for (Otlp b : batches) {
            json.append(b.json()).append('\n');
        }
        return TraceCalls.extract(List.of("t.json"), OtlpSpans.parse(json.toString(), "t.json"), GRAPH);
    }

    private static String evidence(int line, int span) {
        return ObservedCall.evidence("t.json", line, Otlp.TRACE, Otlp.id(span));
    }

    @Test
    void aClientSpanWithAServerSpanOfAnotherServiceUnderItIsACall() {
        TraceCalls.Result r = extract(new Otlp()
                .span("gateway", 1, 0, SERVER)
                .span("gateway", 2, 1, CLIENT)
                .span("orders", 3, 2, SERVER, "http.request.method", "GET", "http.route", "/orders/{id}"));
        assertThat(r.calls()).containsExactly(new ObservedCall("gateway", "orders", "GET /orders/{id}", Otlp.TRACE,
                Otlp.id(3), evidence(1, 3), Otlp.id(1), Otlp.id(1)));
        assertThat(r.notes()).containsExactly("orders→payments: in the graph, no call in traces");
    }

    @Test
    void proxySpansArePassedThroughAndEachTryThatReachedTheCalleeIsOneCall() {
        TraceCalls.Result r = extract(
                new Otlp().span("orders", 1, 0, SERVER).span("orders", 2, 1, CLIENT, "http.method", "POST"),
                new Otlp().span("istio-proxy", 3, 2, CLIENT).span("istio-proxy", 4, 3, SERVER)
                        .span("istio-proxy", 5, 2, CLIENT).span("istio-proxy", 6, 5, SERVER),
                new Otlp().span("payments", 7, 4, SERVER, "http.method", "POST")
                        .span("payments", 8, 6, SERVER, "http.method", "POST"));
        assertThat(r.calls()).extracting(ObservedCall::from, ObservedCall::to, ObservedCall::operation,
                ObservedCall::spanId).containsExactly(
                        org.assertj.core.groups.Tuple.tuple("orders", "payments", "POST", Otlp.id(7)),
                        org.assertj.core.groups.Tuple.tuple("orders", "payments", "POST", Otlp.id(8)));
        assertThat(r.calls().get(0).evidence()).isEqualTo(evidence(3, 7));
        assertThat(r.files()).containsExactly(new TraceFile("t.json", 1, 8, List.of("istio-proxy (4 spans)")));
    }

    @Test
    void withoutAServerSpanTheFirstLabelOfTheServerAddressNamesTheCallee() {
        TraceCalls.Result r = extract(new Otlp()
                .span("orders", 1, 0, SERVER)
                .span("orders", 2, 1, CLIENT, "server.address", "payments.shop.svc.cluster.local",
                        "http.request.method", "POST")
                .span("orders", 3, 1, CLIENT, "net.peer.name", "gateway", "http.method", "GET")
                .span("orders", 4, 1, CLIENT, "server.address", "api.stripe.com")
                .span("orders", 5, 1, CLIENT, "server.address", "api.stripe.com")
                .span("orders", 6, 1, CLIENT)
                .span("orders", 7, 1, CLIENT, "server.address", "orders"));
        assertThat(r.calls()).containsExactly(
                new ObservedCall("orders", "gateway", "GET", Otlp.TRACE, Otlp.id(3), evidence(1, 3), Otlp.id(1),
                        Otlp.id(1)),
                new ObservedCall("orders", "payments", "POST", Otlp.TRACE, Otlp.id(2), evidence(1, 2), Otlp.id(1),
                        Otlp.id(1)));
        assertThat(r.notes()).containsExactly(
                "gateway→orders: in the graph, no call in traces",
                "orders: 1 client span to orders, which names no service of the graph (first: " + evidence(1, 7) + ")",
                "orders: 1 client span with no server span of the graph under them and no server.address (first: "
                        + evidence(1, 6) + ")",
                "orders: 2 client spans to api.stripe.com, which names no service of the graph (first: "
                        + evidence(1, 4) + ")");
    }

    @Test
    void eachCallKnowsTheRequestOfItsCallerAndTheRequestTheSystemServed() {
        TraceCalls.Result r = extract(new Otlp()
                .span("web", 1, 0, CLIENT)
                .span("gateway", 2, 1, SERVER)
                .span("gateway", 3, 2, CLIENT)
                .span("istio-proxy", 4, 3, SERVER)
                .span("orders", 5, 4, SERVER)
                .span("orders", 6, 5, 1)
                .span("orders", 7, 6, CLIENT)
                .span("payments", 8, 7, SERVER)
                .span("orders", 9, 0, 1)
                .span("orders", 10, 9, CLIENT)
                .span("payments", 11, 10, SERVER));
        assertThat(r.calls()).extracting(ObservedCall::spanId, ObservedCall::request, ObservedCall::entry)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Otlp.id(5), Otlp.id(2), Otlp.id(2)),
                        // Through an internal span to the nearest server span of orders.
                        org.assertj.core.groups.Tuple.tuple(Otlp.id(8), Otlp.id(5), Otlp.id(2)),
                        // A job with no server span above it: its topmost span stands for both.
                        org.assertj.core.groups.Tuple.tuple(Otlp.id(11), Otlp.id(9), Otlp.id(9)));
    }

    @Test
    void aClientSpanUnderAServerSpanOfAnotherServiceIsARequestOfItsOwnTopmostSpan() {
        TraceCalls.Result r = extract(new Otlp()
                .span("gateway", 1, 0, SERVER)
                .span("orders", 2, 1, CLIENT)
                .span("payments", 3, 2, SERVER));
        assertThat(r.calls()).extracting(ObservedCall::request, ObservedCall::entry)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(Otlp.id(1), Otlp.id(1)));
    }

    @Test
    void anHttpClientInstrumentedTwiceCountsTheInnerSpanOnly() {
        TraceCalls.Result r = extract(new Otlp()
                .span("gateway", 1, 0, SERVER)
                .span("gateway", 2, 1, CLIENT, "server.address", "orders")
                .span("gateway", 3, 2, CLIENT)
                .span("orders", 4, 3, SERVER));
        assertThat(r.calls()).extracting(ObservedCall::spanId).containsExactly(Otlp.id(4));
    }

    @Test
    void databaseAndBrokerClientSpansAreNotCallsAndCoverageCountsThem() { // #120
        TraceCalls.Result r = extract(new Otlp()
                .span("orders", 1, 0, SERVER)
                .span("orders", 2, 1, CLIENT, "db.system", "hsqldb", "db.statement", "select 1")
                .span("orders", 3, 1, CLIENT, "db.system.name", "postgresql", "server.address", "payments-db")
                .span("orders", 4, 1, CLIENT, "messaging.system", "kafka", "server.address", "payments")
                .span("orders", 5, 1, CLIENT, "server.address", "payments")
                .span("orders", 6, 5, CLIENT, "db.system", "h2")
                .span("web", 7, 0, CLIENT, "db.system", "mysql"));
        assertThat(r.calls()).extracting(ObservedCall::to, ObservedCall::spanId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("payments", Otlp.id(5)));
        assertThat(r.notes()).noneMatch(n -> n.startsWith("orders: "));
        assertThat(r.files()).containsExactly(new TraceFile("t.json", 1, 7, List.of("web (1 span)"),
                List.of("database (3 spans)", "messaging (1 span)")));
    }

    @Test
    void aTryThatDidNotReachTheCalleeIsACallToTheServiceThatServedItsEndpoint() { // ADR 0021
        TraceCalls.Result r = extract(
                new Otlp().span("orders", 9, 0, SERVER, "server.address", "10.0.0.1", "server.port", "53459")
                        .span("payments", 10, 0, SERVER, "server.address", "10.0.0.2", "url.scheme", "http"),
                new Otlp().span("gateway", 1, 0, SERVER)
                        .span("gateway", 2, 1, CLIENT, "server.address", "10.0.0.1", "server.port", "53459",
                                "http.request.method", "POST")
                        .span("gateway", 3, 1, CLIENT, "server.address", "10.0.0.1", "server.port", "53459")
                        // Default port of the scheme on both sides.
                        .span("gateway", 4, 1, CLIENT, "server.address", "10.0.0.2", "url.scheme", "http")
                        // No port and no scheme: no endpoint.
                        .span("gateway", 5, 1, CLIENT, "server.address", "10.0.0.2")
                        // Another port of the same address.
                        .span("gateway", 6, 1, CLIENT, "server.address", "10.0.0.1", "server.port", "8080"));
        assertThat(r.calls()).containsExactly(
                new ObservedCall("gateway", "orders", "POST", Otlp.TRACE, Otlp.id(2), evidence(2, 2), Otlp.id(1),
                        Otlp.id(1)),
                new ObservedCall("gateway", "orders", null, Otlp.TRACE, Otlp.id(3), evidence(2, 3), Otlp.id(1),
                        Otlp.id(1)),
                new ObservedCall("gateway", "payments", null, Otlp.TRACE, Otlp.id(4), evidence(2, 4), Otlp.id(1),
                        Otlp.id(1)));
        assertThat(r.notes()).containsExactly(
                "gateway: 1 client span to 10.0.0.1, which names no service of the graph (first: "
                        + evidence(2, 6) + ")",
                "gateway: 1 client span to 10.0.0.2, which names no service of the graph (first: "
                        + evidence(2, 5) + ")",
                "gateway: 1 client span to 10.0.0.2:80 counted as calls to payments, which served that address "
                        + "(first: " + evidence(2, 4) + "; served: " + evidence(1, 10) + ")",
                "gateway: 2 client spans to 10.0.0.1:53459 counted as calls to orders, which served that address "
                        + "(first: " + evidence(2, 2) + "; served: " + evidence(1, 9) + ")",
                "orders→payments: in the graph, no call in traces");
    }

    @Test
    void anEndpointSeveralServicesServedOrTheCallersOwnLinksNoCall() { // ADR 0021
        TraceCalls.Result r = extract(
                new Otlp().span("orders", 9, 0, SERVER, "server.address", "ingress", "server.port", "443")
                        .span("payments", 10, 0, SERVER, "server.address", "ingress", "server.port", "443")
                        .span("payments", 11, 0, SERVER, "server.address", "10.0.0.3", "server.port", "8080"),
                new Otlp().span("gateway", 1, 0, SERVER)
                        .span("gateway", 2, 1, CLIENT, "server.address", "ingress", "url.scheme", "https"),
                new Otlp().span("payments", 3, 0, SERVER)
                        .span("payments", 4, 3, CLIENT, "server.address", "10.0.0.3", "server.port", "8080"));
        assertThat(r.calls()).isEmpty();
        assertThat(r.notes()).contains(
                "gateway: 1 client span to ingress:443, which several services of the graph served: orders ("
                        + evidence(1, 9) + "), payments (" + evidence(1, 10) + ") (first: " + evidence(2, 2) + ")",
                "payments: 1 client span to 10.0.0.3, which names no service of the graph (first: "
                        + evidence(3, 4) + ")");
    }

    @Test
    void selfCallsMessagingAndUnmatchedCallersStartNoCall() {
        TraceCalls.Result r = extract(new Otlp()
                .span("orders", 1, 0, SERVER)
                .span("orders", 2, 1, CLIENT)
                .span("orders", 3, 2, SERVER)
                .span("orders", 4, 1, 4, "server.address", "payments")
                .span("web", 5, 0, CLIENT)
                .span("gateway", 6, 5, SERVER));
        assertThat(r.calls()).isEmpty();
        assertThat(r.files().get(0).unmatched()).containsExactly("web (1 span)");
    }

    @Test
    void spansExportedTwiceCountOnceAndOrderDoesNotMatter() {
        Otlp batch = new Otlp().span("gateway", 2, 0, CLIENT).span("orders", 3, 2, SERVER);
        TraceCalls.Result twice = extract(batch, batch);
        assertThat(twice.calls()).hasSize(1);
        assertThat(twice.calls().get(0).evidence()).isEqualTo(evidence(1, 3));

        Otlp a = new Otlp().span("gateway", "1".repeat(32), 2, 0, CLIENT).span("orders", "1".repeat(32), 3, 2, SERVER);
        Otlp b = new Otlp().span("gateway", "2".repeat(32), 2, 0, CLIENT).span("orders", "2".repeat(32), 3, 2, SERVER);
        assertThat(extract(a, b).calls()).extracting(ObservedCall::traceId)
                .isEqualTo(extract(b, a).calls().stream().map(ObservedCall::traceId).toList())
                .containsExactly("1".repeat(32), "2".repeat(32));
    }

    @Test
    void filesAreNamedRelativeToTheRootAndUnreadableOnesAreInvalidInput() throws IOException {
        Files.createDirectories(dir.resolve("traces"));
        Path file = Files.writeString(dir.resolve("traces/run.json"),
                new Otlp().span("gateway", 2, 0, CLIENT).span("orders", 3, 2, SERVER).json());
        TraceCalls.Result r = TraceCalls.read(dir, List.of(file), GRAPH);
        assertThat(r.files()).extracting(TraceFile::file).containsExactly("traces/run.json");
        assertThat(r.calls().get(0).evidence()).startsWith("traces/run.json:1 (trace ");

        assertThatThrownBy(() -> TraceCalls.read(dir, List.of(dir.resolve("missing.json")), GRAPH))
                .isInstanceOf(InvalidSpecException.class).hasMessageStartingWith("--traces ")
                .hasMessageContaining("cannot read");
    }
}
