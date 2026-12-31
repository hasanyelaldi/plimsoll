package io.github.hasanyelaldi.plimsoll.collect.circuitbreaker;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.hasanyelaldi.plimsoll.collect.ProjectCollector;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** #98: Spring Cloud CircuitBreaker layers on the edges of {@code edges-hint.yaml} method entries. */
class HintedBreakerTest {

    private static final String FILE = "gateway/src/main/java/p/Web.java";

    @TempDir
    Path dir;

    private void write(String file, String text) throws IOException {
        Files.createDirectories(dir.resolve(file).getParent());
        Files.writeString(dir.resolve(file), text);
    }

    /** A gateway whose {@code Client#call} is hinted; {@code web} is the body of a class with a breaker factory. */
    private ProjectCollector.Result collect(String hintLine, String web) throws IOException {
        write("gateway/src/main/resources/application.yml", """
                resilience4j:
                  retry.instances.r.maxAttempts: 3
                  timelimiter.configs.slow.timeoutDuration: 7s
                """);
        write("gateway/src/main/java/p/Client.java", """
                package p;
                import io.github.resilience4j.retry.annotation.Retry;
                class Client {
                    @Retry(name = "r")
                    Mono<String> call() { return null; }
                }
                """);
        write(FILE, "package p;\nclass Web {\n    ReactiveCircuitBreakerFactory f;\n"
                + "    CircuitBreakerFactory blocking;\n    Client client;\n" + web + "}\n");
        write("gateway/edges-hint.yaml", """
                service: gateway
                methods:
                  - method: p.Client#call
                    to: orders
                    operation: GET /orders
                """ + hintLine);
        write("orders/edges-hint.yaml", "service: orders\n");
        return ProjectCollector.collect(dir);
    }

    private static List<Layer> layers(ProjectCollector.Result r) {
        assertThat(r.graph().edges()).hasSize(1);
        Edge e = r.graph().edges().get(0);
        assertThat(e.to()).isEqualTo("orders");
        return e.layers();
    }

    private static List<String> breakerNotes(ProjectCollector.Result r) {
        return r.notes().stream().filter(n -> n.contains("CircuitBreaker") || n.contains("create(")).toList();
    }

    @Test
    void aHintNamesTheBreakerOfARunTheScannerCannotFollow() throws IOException {
        ProjectCollector.Result r = collect("    circuitBreaker: slow\n", """
                    ReactiveCircuitBreaker make() { return f.create("slow"); }
                    Mono<String> get() { return make().run(client.call()); }
                """);
        List<Layer> layers = layers(r);
        assertThat(layers).hasSize(2);
        Layer breaker = layers.get(0);
        assertThat(breaker.kind()).isEqualTo("resilience4j");
        assertThat(breaker.breaker().name()).isEqualTo(Val.explicit("slow", "gateway/edges-hint.yaml:6"));
        assertThat(breaker.retry().totalAttempts().value()).isEqualTo(1);
        assertThat(breaker.retry().perTryTimeout().value()).isEqualTo(Duration.ofSeconds(7));
        assertThat(breaker.overallTimeout().value()).isEqualTo(Duration.ofSeconds(7));
        assertThat(layers.get(1).retry().totalAttempts().value()).isEqualTo(3);
        assertThat(breakerNotes(r)).singleElement().asString().contains("the TimeLimiter (7 s)");
    }

    @Test
    void withoutAHintTheCallSiteStaysANote() throws IOException {
        ProjectCollector.Result r = collect("", """
                    ReactiveCircuitBreaker make() { return f.create("slow"); }
                """);
        assertThat(layers(r)).hasSize(1);
        assertThat(breakerNotes(r)).containsExactly("gateway: " + FILE + ":6: f.create(\"slow\") is not run where it "
                + "is created; the calls it wraps are not known");
    }

    @Test
    void moreUnfollowedCallSitesThanHintsStayNoted() throws IOException {
        ProjectCollector.Result r = collect("    circuitBreaker: slow\n", """
                    ReactiveCircuitBreaker one() { return f.create("slow"); }
                    ReactiveCircuitBreaker two() { return f.create("slow"); }
                """);
        assertThat(layers(r)).hasSize(2);
        assertThat(breakerNotes(r)).filteredOn(n -> n.contains("is not run where it is created")).hasSize(2);
    }

    @Test
    void aScannedRunAroundAHintedMethodIsOutsideItsRetry() throws IOException {
        ProjectCollector.Result r = collect("", """
                    Mono<String> get() { return f.create("slow").run(client.call()); }
                """);
        List<Layer> layers = layers(r);
        assertThat(layers).extracting(l -> l.retry().totalAttempts().value()).containsExactly(1, 3);
        assertThat(layers.get(0).breaker().name()).isEqualTo(Val.explicit("slow", FILE + ":6"));
        assertThat(breakerNotes(r)).noneMatch(n -> n.contains("not applied"));
    }

    @Test
    void aRunWrittenInTheHintedMethodIsInsideItsRetry() throws IOException {
        write("gateway/src/main/java/p/Inner.java", """
                package p;
                import io.github.resilience4j.retry.annotation.Retry;
                class Inner {
                    ReactiveCircuitBreakerFactory f;
                    @Retry(name = "r")
                    Mono<String> call() { return Mono.defer(() -> f.create("slow").run(helper())); }
                    Mono<String> helper() { return null; }
                }
                """);
        ProjectCollector.Result r = collect("", "");
        write("gateway/edges-hint.yaml", """
                service: gateway
                methods:
                  - { method: p.Inner#call, to: orders, circuitBreaker: slow }
                """);
        r = ProjectCollector.collect(dir);
        assertThat(layers(r)).extracting(l -> l.retry().totalAttempts().value()).containsExactly(3, 1);
        assertThat(layers(r).get(1).breaker().name().evidence()).isEqualTo("gateway/src/main/java/p/Inner.java:6");
    }

    @Test
    void theSameIdInHintAndCodeIsOneLayerAndAnotherIdLosesToTheHint() throws IOException {
        String web = """
                    Mono<String> get() { return f.create("slow").run(client.call()); }
                    Mono<String> again() { return f.create("slow").run(client.call()); }
                """;
        ProjectCollector.Result same = collect("    circuitBreaker: slow\n", web);
        assertThat(layers(same)).hasSize(2);
        assertThat(breakerNotes(same)).noneMatch(n -> n.contains("not applied") || n.contains("runs wrap"));

        ProjectCollector.Result other = collect("    circuitBreaker: other\n", """
                    Mono<String> get() { return f.create("slow").run(client.call()); }
                """);
        assertThat(layers(other)).hasSize(2);
        assertThat(layers(other).get(0).breaker().name().value()).isEqualTo("other");
        assertThat(breakerNotes(other)).contains(
                "gateway: gateway/edges-hint.yaml:6: the hint names CircuitBreaker 'other' around p.Client#call; the "
                        + "run of 'slow' found at " + FILE + ":6 is not applied",
                "gateway: gateway/edges-hint.yaml:6: no reactive create(\"other\") was found in the code; "
                        + "CircuitBreaker 'other' is applied to p.Client#call as the hint says");
    }

    @Test
    void anIdCreatedOnlyOnABlockingFactoryIsNotApplied() throws IOException {
        ProjectCollector.Result r = collect("    circuitBreaker: slow\n", """
                    String get() { return blocking.create("slow").run(() -> "x"); }
                """);
        assertThat(layers(r)).hasSize(1);
        assertThat(breakerNotes(r)).hasSize(2).contains("gateway: gateway/edges-hint.yaml:6: CircuitBreaker 'slow' is "
                + "not applied to p.Client#call; the code creates it only in a way that is not modelled");
    }
}
