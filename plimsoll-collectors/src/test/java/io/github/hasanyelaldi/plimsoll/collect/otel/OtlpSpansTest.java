package io.github.hasanyelaldi.plimsoll.collect.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.hasanyelaldi.plimsoll.collect.otel.OtlpSpans.Span;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR 0020: OTLP JSON, one object or newline-delimited batches. */
class OtlpSpansTest {

    @Test
    void readsTheOpenTelemetryProtoExample() throws IOException {
        String json = Files.readString(Path.of("src/test/resources/otel/opentelemetry-proto-example.json"));
        assertThat(OtlpSpans.parse(json, "example.json")).singleElement().satisfies(s -> {
            assertThat(s.file()).isEqualTo("example.json");
            assertThat(s.line()).isEqualTo(29);
            assertThat(s.traceId()).isEqualTo("5b8efff798038103d269b633813fc60c");
            assertThat(s.spanId()).isEqualTo("eee19b7ec3c1b174");
            assertThat(s.parentSpanId()).isEqualTo("eee19b7ec3c1b173");
            assertThat(s.kind()).isEqualTo(OtlpSpans.KIND_SERVER);
            assertThat(s.service()).isEqualTo("my.service");
            assertThat(s.attributes()).containsEntry("my.span.attr", "some value");
        });
    }

    @Test
    void newlineDelimitedBatchesAreReadWithTheirLines() {
        String first = new Otlp().span("orders", 1, 0, 2, "http.route", "/orders").json();
        String second = new Otlp().span("payments", 2, 1, 3).json();
        List<Span> spans = OtlpSpans.parse(first + "\n" + second + "\n", "t.jsonl");
        assertThat(spans).extracting(Span::service, Span::line, Span::parentSpanId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("orders", 1, null),
                        org.assertj.core.groups.Tuple.tuple("payments", 2, Otlp.id(1)));
    }

    @Test
    void intAndBoolAttributesAndAnAbsentKindAreRead() {
        String json = """
                {"resourceSpans":[{"resource":{"attributes":[]},"scopeSpans":[{"spans":[
                  {"traceId":"0af7651916cd43dd8448eb211c80319c","spanId":"00f067aa0ba902b7","parentSpanId":"",
                   "attributes":[{"key":"http.request.resend_count","value":{"intValue":"2"}},
                                 {"key":"n","value":{"intValue":3}},{"key":"b","value":{"boolValue":true}}]}]}]}]}
                """;
        Span s = OtlpSpans.parse(json, "t.json").get(0);
        assertThat(s.kind()).isZero();
        assertThat(s.service()).isNull();
        assertThat(s.parentSpanId()).isNull();
        assertThat(s.attributes()).containsEntry("http.request.resend_count", "2").containsEntry("n", "3")
                .containsEntry("b", "true");
    }

    @Test
    void theOldSemanticConventionNamesAreAFallback() {
        Span s = OtlpSpans.parse(new Otlp().span("a", 1, 0, 3, "http.method", "GET").json(), "t.json").get(0);
        assertThat(s.attribute("http.request.method", "http.method")).isEqualTo("GET");
        assertThat(s.attribute("server.address", "net.peer.name")).isNull();
    }

    @Test
    void anythingElseIsInvalidInput() {
        assertThatThrownBy(() -> OtlpSpans.parse("{\"resourceMetrics\":[]}", "m.json"))
                .isInstanceOf(InvalidSpecException.class).hasMessage("m.json:1: not OTLP JSON traces: no resourceSpans "
                        + "(ADR 0020)");
        assertThatThrownBy(() -> OtlpSpans.parse("", "e.json")).isInstanceOf(InvalidSpecException.class)
                .hasMessage("e.json: no OTLP JSON object");
        assertThatThrownBy(() -> OtlpSpans.parse("{\"resourceSpans\":", "x.json"))
                .isInstanceOf(InvalidSpecException.class).hasMessageStartingWith("x.json: invalid JSON: ");
        String kindName = new Otlp().span("a", 1, 0, 2).json().replace("\"kind\":2", "\"kind\":\"SPAN_KIND_SERVER\"");
        assertThatThrownBy(() -> OtlpSpans.parse(kindName, "k.json")).isInstanceOf(InvalidSpecException.class)
                .hasMessageContaining("k.json:1: span kind must be an integer");
        String base64 = new Otlp().span("a", 1, 0, 2).json().replace(Otlp.TRACE, "CvdlGRbNQ92ESOshHIAxnA==");
        assertThatThrownBy(() -> OtlpSpans.parse(base64, "b.json")).isInstanceOf(InvalidSpecException.class)
                .hasMessage("b.json:1: traceId must be a hex string (OTLP JSON), not base64");
        assertThatThrownBy(() -> OtlpSpans.parse("{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[{}]}]}]}",
                "n.json")).isInstanceOf(InvalidSpecException.class).hasMessage("n.json:1: span without traceId");
    }
}
