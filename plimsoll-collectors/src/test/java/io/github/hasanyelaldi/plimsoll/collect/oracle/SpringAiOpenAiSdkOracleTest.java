package io.github.hasanyelaldi.plimsoll.collect.oracle;

import static org.assertj.core.api.Assertions.assertThat;

import com.openai.core.RequestOptions;
import com.openai.core.Sleeper;
import com.openai.core.http.HttpClient;
import com.openai.core.http.HttpMethod;
import com.openai.core.http.HttpRequest;
import com.openai.core.http.HttpResponse;
import com.openai.core.http.RetryingHttpClient;
import com.openai.errors.OpenAIIoException;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Oracle for Spring AI's OpenAI chat model on the OpenAI Java SDK (#108, 2.0.0-M5 and later): real Spring Boot binds
 * {@code spring.ai.openai.*}, the real {@code OpenAiChatModel} calls the real SDK client, and an OkHttp interceptor
 * answers in place of the network and counts the tries. Error responses carry {@code Retry-After-Ms: 0}, so nothing
 * sleeps; the SDK's own back-off and its I/O errors are read from its {@code RetryingHttpClient} with a sleeper that
 * only records.
 */
class SpringAiOpenAiSdkOracleTest {

    /** What reached the wire: one path and one request timeout (OkHttp's call timeout) per try. */
    private record Wire(int status, List<String> paths, List<Duration> timeouts) {}

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(OpenAiChatAutoConfiguration.class)
    static class App {

        @Bean
        ToolCallingManager tools() {
            return ToolCallingManager.builder().build();
        }

        @Bean
        OpenAiHttpClientBuilderCustomizer wire(Wire wire) {
            return builder -> builder.interceptor(chain -> {
                wire.paths().add(chain.request().method() + " " + chain.request().url().encodedPath());
                wire.timeouts().add(Duration.ofNanos(chain.call().timeout().timeoutNanos()));
                return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(wire.status()).message("").header("Retry-After-Ms", "0")
                        .body(ResponseBody.create("{\"error\":{\"message\":\"x\"}}", MediaType.get("application/json")))
                        .build();
            });
        }
    }

    /** One chat call that is answered with {@code status} every time. */
    private static Wire call(int status, String... properties) {
        Wire wire = new Wire(status, new ArrayList<>(), new ArrayList<>());
        List<String> args = new ArrayList<>(List.of(properties));
        args.add("--spring.ai.model.chat=openai"); // off for the other oracles, see the POM
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .initializers(c -> c.getBeanFactory().registerSingleton("wireLog", wire))
                .properties("spring.main.banner-mode=off", "spring.config.location=optional:classpath:none.yml",
                        "spring.ai.openai.api-key=test", "spring.ai.openai.base-url=http://openai.test/v1")
                .run(args.toArray(String[]::new))) {
            try {
                context.getBean(OpenAiChatModel.class).call(new Prompt("hi"));
            } catch (RuntimeException expected) {
                return wire;
            }
        }
        throw new AssertionError("the call did not fail");
    }

    private static int tries(int status, String... properties) {
        return call(status, properties).paths().size();
    }

    @Test
    void maxRetriesCountsRetriesOnlyAndSpringAiSetsThreeNotTheSdksTwo() {
        assertThat(tries(503)).isEqualTo(4);
        assertThat(tries(503, "--spring.ai.openai.max-retries=1")).isEqualTo(2);
        assertThat(tries(503, "--spring.ai.openai.max-retries=0")).isEqualTo(1);
        assertThat(call(503).paths()).containsOnly("POST /v1/chat/completions");
    }

    @Test
    void theChatPropertyWinsUnlessItIsTheDefaultThree() {
        assertThat(tries(503, "--spring.ai.openai.max-retries=1", "--spring.ai.openai.chat.max-retries=2")).isEqualTo(3);
        assertThat(tries(503, "--spring.ai.openai.max-retries=1", "--spring.ai.openai.chat.max-retries=3")).isEqualTo(2);
    }

    @Test
    void springAiRetryPropertiesDoNotApply() {
        assertThat(tries(503, "--spring.ai.retry.max-attempts=7")).isEqualTo(4);
    }

    @Test
    void theDeprecatedChatOptionsPropertiesDoNotReachTheClient() {
        assertThat(tries(503, "--spring.ai.openai.chat.options.max-retries=1")).isEqualTo(4);
        assertThat(call(400, "--spring.ai.openai.chat.options.timeout=7s").timeouts())
                .containsExactly(Duration.ofSeconds(60));
    }

    @Test
    void requestTimeoutConflictRateLimitAndServerErrorsAreRetried() {
        for (int status : new int[] {408, 409, 429, 500, 501, 502, 503, 504}) {
            assertThat(tries(status, "--spring.ai.openai.max-retries=1")).as("%d", status).isEqualTo(2);
        }
        for (int status : new int[] {400, 401, 403, 404, 422}) {
            assertThat(tries(status, "--spring.ai.openai.max-retries=1")).as("%d", status).isEqualTo(1);
        }
    }

    @Test
    void theTimeoutBoundsEachTryAndTheChatPropertyWins() {
        assertThat(call(503, "--spring.ai.openai.max-retries=1").timeouts())
                .containsExactly(Duration.ofSeconds(60), Duration.ofSeconds(60));
        assertThat(call(400, "--spring.ai.openai.timeout=5s").timeouts()).containsExactly(Duration.ofSeconds(5));
        assertThat(call(400, "--spring.ai.openai.timeout=5s", "--spring.ai.openai.chat.timeout=9s").timeouts())
                .containsExactly(Duration.ofSeconds(9));
        assertThat(call(400, "--spring.ai.openai.timeout=5s", "--spring.ai.openai.chat.timeout=60s").timeouts())
                .containsExactly(Duration.ofSeconds(60));
        assertThat(call(400, "--spring.ai.openai.timeout=0").timeouts()).containsExactly(Duration.ZERO); // no limit
    }

    // ---- the SDK's retrying client -------------------------------------------------------

    private static final class RecordingSleeper implements Sleeper {
        private final List<Duration> waits = new ArrayList<>();

        @Override
        public void sleep(Duration duration) {
            waits.add(duration);
        }

        @Override
        public CompletableFuture<Void> sleepAsync(Duration duration) {
            waits.add(duration);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {}
    }

    private record Outcome(int tries, List<Duration> waits, Throwable thrown) {}

    private static Outcome failing(int maxRetries, RuntimeException error) {
        int[] tries = new int[1];
        RecordingSleeper sleeper = new RecordingSleeper();
        HttpClient failing = new HttpClient() {
            @Override
            public HttpResponse execute(HttpRequest request, RequestOptions options) {
                tries[0]++;
                throw error;
            }

            @Override
            public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions options) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void close() {}
        };
        HttpClient client = RetryingHttpClient.builder().httpClient(failing).sleeper(sleeper).maxRetries(maxRetries)
                .build();
        try {
            client.execute(HttpRequest.builder().method(HttpMethod.POST).baseUrl("http://openai.test").build(),
                    RequestOptions.none());
        } catch (RuntimeException e) {
            return new Outcome(tries[0], sleeper.waits, e);
        }
        throw new AssertionError("the call did not fail");
    }

    /** Spring AI's HTTP client wraps every IOException of the exchange (connect, reset, timeout) in this one. */
    @Test
    void ioErrorsAreRetriedAndTheLastOneIsThrownAsItIs() {
        OpenAIIoException error = new OpenAIIoException("Request failed", new IOException("reset"));
        Outcome o = failing(3, error);
        assertThat(o.tries()).isEqualTo(4);
        assertThat(o.thrown()).isSameAs(error);
        assertThat(failing(3, new IllegalStateException("x")).tries()).isEqualTo(1);
    }

    @Test
    void theBackoffDoublesFromHalfASecondUpToEightSecondsLessAJitterOfUpToAQuarter() {
        double[] nominal = {0.5, 1, 2, 4, 8, 8, 8};
        List<Double> firstWaits = new ArrayList<>();
        for (int run = 0; run < 20; run++) {
            List<Duration> waits = failing(nominal.length, new OpenAIIoException("x", new IOException())).waits();
            assertThat(waits).hasSize(nominal.length);
            for (int i = 0; i < nominal.length; i++) {
                double seconds = waits.get(i).toNanos() / (double) TimeUnit.SECONDS.toNanos(1);
                assertThat(seconds).isBetween(nominal[i] * 0.75 - 1e-6, nominal[i] + 1e-6);
            }
            firstWaits.add((double) waits.get(0).toNanos());
        }
        assertThat(firstWaits.stream().distinct().count()).isGreaterThan(1); // jitter
    }
}
