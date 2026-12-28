package io.github.hasanyelaldi.plimsoll.collect.springai;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.hasanyelaldi.plimsoll.collect.kb.DefaultsKb;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties;
import io.github.hasanyelaldi.plimsoll.model.Durations;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import io.github.hasanyelaldi.plimsoll.model.FailureClass;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.RetryPolicy;
import io.github.hasanyelaldi.plimsoll.model.Source;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** #19: a Spring AI OpenAI starter becomes an edge to the external service openai with a spring-ai layer. */
class SpringAiCollectorTest {

    @TempDir
    Path root;

    private static final String PARENT = """
            <project>
              <properties>
                <spring-ai.version>2.0.0-M1</spring-ai.version>
              </properties>
            </project>
            """;

    private static String pom(String starter, String management) {
        return """
                <project>
                  <parent><artifactId>shop</artifactId></parent>
                  <dependencies>
                    <dependency>
                      <groupId>org.springframework.ai</groupId>
                      <artifactId>%s</artifactId>
                    </dependency>
                  </dependencies>
                  <dependencyManagement>
                    <dependencies>
                      %s
                    </dependencies>
                  </dependencyManagement>
                </project>
                """.formatted(starter, management);
    }

    private static final String BOM = """
            <dependency>
                <groupId>org.springframework.ai</groupId>
                <artifactId>spring-ai-bom</artifactId>
                <version>${spring-ai.version}</version>
                <type>pom</type>
                <scope>import</scope>
              </dependency>""";

    private SpringAiCollector.Result collect(String pom, String yaml) throws IOException {
        return collect(pom, yaml, null);
    }

    private SpringAiCollector.Result collect(String pom, String yaml, EdgesHint hint) throws IOException {
        Files.writeString(root.resolve("pom.xml"), PARENT);
        Path module = root.resolve("genai");
        Files.createDirectories(module.resolve("src/main/resources"));
        Files.writeString(module.resolve("pom.xml"), pom);
        if (yaml != null) {
            Files.writeString(module.resolve("src/main/resources/application.yml"), yaml);
        }
        return SpringAiCollector.collect(root, module, "genai", SpringProperties.forService(root, module), hint,
                DefaultsKb.classpath());
    }

    @Test
    void theDefaultsGiveElevenTriesWithExponentialBackoffToTheExternalProvider() throws IOException {
        SpringAiCollector.Result r = collect(pom("spring-ai-starter-model-openai", BOM), null);
        assertThat(r.modelled()).isTrue();
        assertThat(r.external()).containsExactly("openai");
        Edge e = r.edges().get(0);
        assertThat(e.location()).isEqualTo("genai→openai");
        assertThat(e.operation()).isEqualTo("POST /v1/chat/completions");
        assertThat(e.idempotent().isKnown()).isFalse();
        assertThat(e.fanout().isKnown()).isFalse();

        Layer layer = e.layers().get(0);
        RetryPolicy p = layer.retry();
        assertThat(layer.kind()).isEqualTo("spring-ai");
        assertThat(p.totalAttempts().value()).isEqualTo(11);
        assertThat(p.totalAttempts().source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(p.totalAttempts().evidence())
                .startsWith("max-attempts not set in spring.ai.retry; Spring AI 2.0.0-M1 (genai/pom.xml:11, "
                        + "pom.xml:3 (spring-ai.version)); spring-ai 2.0.0-M1, 2.0.3 default (verified by oracle)")
                .endsWith("(max-attempts 10 + 1: it counts retries only)");
        assertThat(p.initialBackoff().value()).isEqualTo(Duration.ofSeconds(2));
        assertThat(p.multiplier().value()).isEqualTo(5.0);
        assertThat(p.maxBackoff().value()).isEqualTo(Duration.ofMinutes(3));
        assertThat(p.jitter().value()).isFalse();
        assertThat(p.perTryTimeout().isKnown()).isFalse();
        assertThat(layer.overallTimeout().value()).isEqualTo(Durations.UNLIMITED);

        assertThat(layer.conditions().retried().value()).containsExactlyInAnyOrder(FailureClass.NOT_SENT,
                FailureClass.RESET, FailureClass.TIMEOUT, FailureClass.STATUS_500, FailureClass.STATUS_502,
                FailureClass.STATUS_503, FailureClass.STATUS_504, FailureClass.STATUS_5XX_OTHER);
        assertThat(layer.conditions().givesUpAs().value()).containsEntry(FailureClass.TIMEOUT,
                java.util.Set.of(FailureClass.TIMEOUT));
        assertThat(r.notes()).singleElement().satisfies(n -> assertThat(n)
                .startsWith("genai→openai: Spring AI 2.0.0-M1 (").contains("stream() does not retry"));
    }

    @Test
    void retryPropertiesAreReadWithFileAndLine() throws IOException {
        SpringAiCollector.Result r = collect(pom("spring-ai-starter-model-openai", BOM), """
                spring:
                  ai:
                    retry:
                      max-attempts: 3
                      on-client-errors: true
                      on-http-codes: 429
                      exclude-on-http-codes: [ 503, 400 ]
                      backoff:
                        initial-interval: 500ms
                        multiplier: 2
                        max-interval: 4s
                """);
        RetryPolicy p = r.edges().get(0).layers().get(0).retry();
        String yml = "genai/src/main/resources/application.yml";
        assertThat(p.totalAttempts()).isEqualTo(Val.explicit(4, yml + ":4 (max-attempts 3 + 1: it counts retries "
                + "only)"));
        assertThat(p.initialBackoff()).isEqualTo(Val.explicit(Duration.ofMillis(500), yml + ":9"));
        assertThat(p.multiplier()).isEqualTo(Val.explicit(2.0, yml + ":10"));
        assertThat(p.maxBackoff()).isEqualTo(Val.explicit(Duration.ofSeconds(4), yml + ":11"));
        assertThat(p.retryOn().value()).containsExactlyInAnyOrder("ResourceAccessException", "TransientAiException",
                "on-client-errors", "429", "not 503", "not 400");
        // 503 is excluded; 400 is only part of status-4xx-other, so that class stays
        assertThat(r.edges().get(0).layers().get(0).conditions().retried().value()).containsExactlyInAnyOrder(
                FailureClass.NOT_SENT, FailureClass.RESET, FailureClass.TIMEOUT, FailureClass.STATUS_500,
                FailureClass.STATUS_502, FailureClass.STATUS_504, FailureClass.STATUS_5XX_OTHER,
                FailureClass.STATUS_409, FailureClass.STATUS_429, FailureClass.STATUS_4XX_OTHER);
    }

    @Test
    void aPlaceholderIsUnknownNotGuessed() throws IOException {
        SpringAiCollector.Result r = collect(pom("spring-ai-starter-model-openai", BOM), """
                spring.ai.retry.max-attempts: ${AI_RETRIES:2}
                """);
        Val<Integer> total = r.edges().get(0).layers().get(0).retry().totalAttempts();
        assertThat(total.isKnown()).isFalse();
        assertThat(total.evidence()).contains("is a placeholder (${AI_RETRIES:2})");
    }

    @Test
    void anOperationsHintGivesTheIdempotency() throws IOException {
        EdgesHint hint = EdgesHint.parse("""
                service: genai
                operations:
                  - { to: openai, operation: POST /v1/chat/completions, idempotent: true }
                """, "edges-hint.yaml");
        Edge e = collect(pom("spring-ai-starter-model-openai", BOM), null, hint).edges().get(0);
        assertThat(e.idempotent().value()).isTrue();
        assertThat(e.idempotent().source()).isEqualTo(Source.EXPLICIT);
    }

    @Test
    void otherStartersAndUnverifiedVersionsAreNotesOnly() throws IOException {
        SpringAiCollector.Result other = collect(pom("spring-ai-starter-model-anthropic", BOM), null);
        assertThat(other.modelled()).isFalse();
        assertThat(other.edges()).isEmpty();
        assertThat(other.notes()).singleElement().satisfies(n -> assertThat(n).isEqualTo("genai/pom.xml:4: Spring AI "
                + "model starter spring-ai-starter-model-anthropic: its calls to the provider are not modelled (#19 "
                + "models spring-ai-starter-model-openai)"));

        SpringAiCollector.Result old = collect(pom("spring-ai-starter-model-openai",
                BOM.replace("${spring-ai.version}", "1.1.8")), null);
        assertThat(old.edges()).isEmpty();
        assertThat(old.notes()).singleElement().satisfies(n -> assertThat(n)
                .startsWith("genai/pom.xml:4: Spring AI 1.1.8 (genai/pom.xml:11)")
                .contains("not verified for this version"));

        SpringAiCollector.Result noVersion = collect(pom("spring-ai-starter-model-openai", ""), null);
        assertThat(noVersion.edges()).isEmpty();
        assertThat(noVersion.notes()).singleElement().satisfies(n -> assertThat(n).contains("version of "
                + "spring-ai-starter-model-openai not found"));
    }

    @Test
    void aModuleWithoutAPomOrStarterGivesNothing() throws IOException {
        Path module = Files.createDirectories(root.resolve("plain"));
        assertThat(SpringAiCollector.collect(root, module, "plain", SpringProperties.forService(root, module), null,
                DefaultsKb.classpath()).edges()).isEmpty();
        SpringAiCollector.Result r = collect("<project><dependencies/></project>", null);
        assertThat(r.edges()).isEmpty();
        assertThat(r.notes()).isEmpty();
    }

    // ---- #108: the OpenAI Java SDK, 2.0.0-M5 and later ------------------------------------

    private SpringAiCollector.Result sdk(String version, String yaml) throws IOException {
        return collect(pom("spring-ai-starter-model-openai", BOM.replace("${spring-ai.version}", version)), yaml);
    }

    private static Layer only(SpringAiCollector.Result r) {
        return r.edges().get(0).layers().get(0);
    }

    @Test
    void fromM5OnTheSdkClientGivesFourTriesOfSixtySecondsWithJitteredBackoff() throws IOException {
        for (String version : new String[] {"2.0.0-M5", "2.0.0", "2.0.3", "2.1.1"}) {
            SpringAiCollector.Result r = sdk(version, null);
            assertThat(r.modelled()).isTrue();
            assertThat(r.external()).containsExactly("openai");
            assertThat(r.edges().get(0).operation()).isEqualTo("POST /v1/chat/completions");
            Layer layer = only(r);
            RetryPolicy p = layer.retry();
            assertThat(layer.kind()).isEqualTo("spring-ai");
            assertThat(p.totalAttempts().value()).isEqualTo(4);
            assertThat(p.totalAttempts().source()).isEqualTo(Source.LIBRARY_DEFAULT);
            assertThat(p.totalAttempts().evidence()).startsWith("max-retries not set in spring.ai.openai.chat or "
                    + "spring.ai.openai; Spring AI " + version + " (genai/pom.xml:11)");
            assertThat(p.perTryTimeout().value()).isEqualTo(Duration.ofSeconds(60));
            assertThat(p.initialBackoff().value()).isEqualTo(Duration.ofMillis(500));
            assertThat(p.multiplier().value()).isEqualTo(2.0);
            assertThat(p.maxBackoff().value()).isEqualTo(Duration.ofSeconds(8));
            assertThat(p.jitter().value()).isTrue();
            assertThat(layer.overallTimeout().value()).isEqualTo(Durations.UNLIMITED);
            assertThat(layer.conditions().retried().value()).containsExactlyInAnyOrder(FailureClass.values());
            assertThat(layer.conditions().givesUpAs().isKnown()).isTrue();
            assertThat(r.notes()).singleElement().satisfies(n -> assertThat(n)
                    .startsWith("genai→openai: Spring AI " + version + " (").contains("OpenAI Java SDK retries"));
        }
    }

    @Test
    void theChatPropertyWinsOverTheCommonOneUnlessItEqualsTheDefault() throws IOException {
        String yml = "genai/src/main/resources/application.yml";
        RetryPolicy p = only(sdk("2.0.3", """
                spring.ai.openai.max-retries: 1
                spring.ai.openai.timeout: 5s
                spring.ai.openai.chat.max-retries: 5
                spring.ai.openai.chat.timeout: 9s
                """)).retry();
        assertThat(p.totalAttempts()).isEqualTo(Val.explicit(6, yml + ":3 (max-retries 5 + 1: it counts retries only)"));
        assertThat(p.perTryTimeout()).isEqualTo(Val.explicit(Duration.ofSeconds(9), yml + ":4"));

        String defaults = """
                spring.ai.openai.max-retries: 1
                spring.ai.openai.timeout: 5s
                spring.ai.openai.chat.max-retries: 3
                spring.ai.openai.chat.timeout: 60s
                """;
        p = only(sdk("2.0.3", defaults)).retry();
        assertThat(p.totalAttempts().value()).isEqualTo(2);
        assertThat(p.totalAttempts().evidence()).startsWith(yml + ":1 (spring.ai.openai.chat.max-retries at " + yml
                + ":3 equals the default");
        assertThat(p.perTryTimeout().value()).isEqualTo(Duration.ofSeconds(60));
        assertThat(only(sdk("2.0.0", defaults)).retry().perTryTimeout().value()).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void aTimeoutThatVersion201IgnoresIsANoteAndTheDefaultApplies() throws IOException {
        SpringAiCollector.Result r = sdk("2.0.1", "spring.ai.openai.timeout: 5s\n");
        assertThat(only(r).retry().perTryTimeout().value()).isEqualTo(Duration.ofSeconds(60));
        assertThat(only(r).retry().perTryTimeout().source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(r.notes()).anyMatch(n -> n.startsWith("genai→openai: genai/src/main/resources/application.yml:1: "
                + "spring.ai.openai.timeout does not apply: Spring AI 2.0.1 "));
    }

    @Test
    void springAiRetrySettingsDoNotApplyToTheSdkAndSaySo() throws IOException {
        SpringAiCollector.Result r = sdk("2.0.3", """
                spring.ai.retry.max-attempts: 7
                spring.ai.openai.chat.options.max-retries: 1
                """);
        assertThat(only(r).retry().totalAttempts().value()).isEqualTo(4);
        assertThat(r.notes()).hasSize(3)
                .anyMatch(n -> n.contains("application.yml:1: spring.ai.retry.max-attempts does not apply"))
                .anyMatch(n -> n.contains("application.yml:2: spring.ai.openai.chat.options.max-retries does not apply"));
    }

    @Test
    void anSdkPlaceholderIsUnknownAndAZeroTimeoutIsNone() throws IOException {
        RetryPolicy p = only(sdk("2.0.3", """
                spring.ai.openai.max-retries: ${RETRIES:1}
                spring.ai.openai.timeout: 0
                """)).retry();
        assertThat(p.totalAttempts().isKnown()).isFalse();
        assertThat(p.totalAttempts().evidence()).contains("is a placeholder (${RETRIES:1})");
        assertThat(p.perTryTimeout().value()).isEqualTo(Durations.UNLIMITED);
    }
}
