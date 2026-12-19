package io.github.hasanyelaldi.plimsoll.collect.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.hasanyelaldi.plimsoll.collect.http.HttpClientCollector.EdgeKey;
import io.github.hasanyelaldi.plimsoll.collect.kb.DefaultsKb;
import io.github.hasanyelaldi.plimsoll.collect.resilience4j.EdgesHint;
import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.model.FailureClass;
import io.github.hasanyelaldi.plimsoll.model.Layer;
import io.github.hasanyelaldi.plimsoll.model.RetryConditions;
import io.github.hasanyelaldi.plimsoll.model.RetryPolicy;
import io.github.hasanyelaldi.plimsoll.model.Source;
import io.github.hasanyelaldi.plimsoll.model.Val;
import io.github.hasanyelaldi.plimsoll.collect.http.ClientCallScanner.ClientCall;
import io.github.hasanyelaldi.plimsoll.model.Durations;
import io.github.hasanyelaldi.plimsoll.model.Edge;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HttpClientCollectorTest {

    private static final String HINT = """
            service: api-gateway
            methods:
              - { method: p.Customers#getOwner, to: customers-service, operation: "GET /owners/{id}", client: webclient-loadbalanced }
              - { method: p.Ai#addOwner, to: customers-service, operation: POST /owners, client: restclient }
              - { method: p.Other#call, to: vets-service }
            """;

    private static HttpClientCollector.Result collect(String applicationYml) {
        return collect(applicationYml, DefaultsKb.classpath());
    }

    private static HttpClientCollector.Result collect(String applicationYml, DefaultsKb kb) {
        return HttpClientCollector.collect(SpringProperties.parse(applicationYml, "application.yml"),
                EdgesHint.parse(HINT, "edges-hint.yaml"), kb);
    }

    private static Layer webClient(HttpClientCollector.Result r) {
        return r.layers().get(new EdgeKey("api-gateway", "customers-service", "GET /owners/{id}"));
    }

    @Test
    void loadBalancerRetryIsOffByDefault() {
        Layer layer = webClient(collect("server.port: 8080"));
        assertThat(layer.kind()).isEqualTo("http-client");
        Val<Integer> attempts = layer.retry().totalAttempts();
        assertThat(attempts.value()).isEqualTo(1);
        assertThat(attempts.source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(attempts.evidence())
                .contains("LoadBalancer retry off", "spring.cloud.loadbalancer.retry.enabled not set",
                        "spring-cloud-loadbalancer 5.0.0, 5.0.3 default (verified by oracle)");
    }

    @Test
    void webClientHasNoResponseTimeout() {
        Layer layer = webClient(collect("server.port: 8080"));
        assertThat(layer.retry().perTryTimeout().value()).isEqualTo(Durations.UNLIMITED);
        assertThat(layer.retry().perTryTimeout().source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(layer.retry().perTryTimeout().evidence())
                .contains("response timeout of WebClient.builder()", "spring-web 7.0.2, 7.0.9 default (verified by oracle)");
        assertThat(layer.overallTimeout().value()).isEqualTo(Durations.UNLIMITED);
    }

    @Test
    void enabledRetryUsesTheLibraryDefaultsSameZeroNextOne() {
        RetryPolicy retry = webClient(collect("spring.cloud.loadbalancer.retry.enabled: true")).retry();
        assertThat(retry.totalAttempts().value()).isEqualTo(2);
        assertThat(retry.totalAttempts().source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(retry.totalAttempts().evidence()).contains("(same instance 0 + 1) x (next instance 1 + 1)",
                "application.yml:1 (spring.cloud.loadbalancer.retry.enabled)");
        assertThat(retry.initialBackoff().value()).isEqualTo(Duration.ZERO);
        assertThat(retry.maxBackoff().value()).isEqualTo(Duration.ZERO);
        assertThat(retry.multiplier().value()).isEqualTo(1.0);
        assertThat(retry.jitter().value()).isFalse();
        assertThat(retry.retryOn().value()).contains("java.io.IOException", "java.util.concurrent.TimeoutException")
                .noneMatch(c -> c.startsWith("status"));
    }

    @Test
    void explicitRetriesMultiply() {
        Val<Integer> attempts = webClient(collect("""
                spring:
                  cloud:
                    loadbalancer:
                      retry:
                        enabled: true
                        max-retries-on-same-service-instance: 1
                        maxRetriesOnNextServiceInstance: 2
                """)).retry().totalAttempts();
        assertThat(attempts.value()).isEqualTo(6);
        assertThat(attempts.source()).isEqualTo(Source.EXPLICIT);
        assertThat(attempts.evidence()).contains("application.yml:6", "application.yml:7");
    }

    @Test
    void retryableStatusCodesAreForGetOnlyUnlessRetryOnAllOperations() {
        String base = """
                spring.cloud.loadbalancer.retry:
                  enabled: true
                  retryable-status-codes: 503, 502
                """;
        assertThat(webClient(collect(base)).retry().retryOn().value())
                .contains("status 502 (GET only)", "status 503 (GET only)", "java.io.IOException");
        assertThat(webClient(collect(base + "  retry-on-all-operations: true\n")).retry().retryOn().value())
                .contains("status 502", "status 503");
    }

    /** ADR 0014: the retryable exceptions and status codes as failure classes; a service without instances is a 503. */
    @Test
    void retryConditionsMapToFailureClasses() {
        RetryConditions c = webClient(collect("spring.cloud.loadbalancer.retry.enabled: true")).conditions();
        assertThat(c.retried().value()).containsExactlyInAnyOrder(FailureClass.NOT_SENT, FailureClass.RESET,
                FailureClass.TIMEOUT);
        assertThat(c.retried().source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(c.givesUpAs().value()).containsEntry(FailureClass.NOT_SENT,
                Set.of(FailureClass.NOT_SENT, FailureClass.STATUS_503));

        RetryConditions codes = webClient(collect("""
                spring.cloud.loadbalancer.retry:
                  enabled: true
                  retryable-status-codes: 503, 429
                """)).conditions();
        assertThat(codes.retried().value()).containsExactlyInAnyOrder(FailureClass.NOT_SENT, FailureClass.RESET,
                FailureClass.TIMEOUT, FailureClass.STATUS_503, FailureClass.STATUS_429);
        assertThat(codes.retried().source()).isEqualTo(Source.EXPLICIT);
    }

    @Test
    void retryOffStillSaysWhatTheLoadBalancerPassesOn() {
        Layer layer = webClient(collect("server.port: 8080"));
        assertThat(layer.retry().totalAttempts().value()).isEqualTo(1);
        assertThat(layer.conditions().givesUpAs().source()).isEqualTo(Source.LIBRARY_DEFAULT);
    }

    @Test
    void placeholderSwitchIsUnknown() {
        Val<Integer> attempts = webClient(collect("spring.cloud.loadbalancer.retry.enabled: ${LB_RETRY:false}"))
                .retry().totalAttempts();
        assertThat(attempts.source()).isEqualTo(Source.UNKNOWN);
        assertThat(attempts.evidence()).contains("placeholder ${LB_RETRY:false}");
    }

    @Test
    void perClientPropertiesAreNotModelledAndNoted() {
        HttpClientCollector.Result r = collect("spring.cloud.loadbalancer.clients.customers-service.retry.enabled: true");
        assertThat(webClient(r).retry().totalAttempts().source()).isEqualTo(Source.UNKNOWN);
        assertThat(r.notes()).singleElement().asString()
                .startsWith("customers-service: spring.cloud.loadbalancer.clients.customers-service.* found");
    }

    @Test
    void backoffIsNotModelledAndNoted() {
        HttpClientCollector.Result r = collect("""
                spring.cloud.loadbalancer.retry:
                  enabled: true
                  backoff.enabled: true
                """);
        RetryPolicy retry = webClient(r).retry();
        assertThat(retry.totalAttempts().value()).isEqualTo(2);
        assertThat(retry.initialBackoff().source()).isEqualTo(Source.UNKNOWN);
        assertThat(retry.jitter().source()).isEqualTo(Source.UNKNOWN);
        assertThat(r.notes()).singleElement().asString().contains("LoadBalancer backoff is not modelled yet");
    }

    @Test
    void customRetryableExceptionsAreNotModelledAndNoted() {
        HttpClientCollector.Result r = collect("""
                spring.cloud.loadbalancer.retry:
                  enabled: true
                  retry-on-all-exceptions: true
                """);
        assertThat(webClient(r).retry().retryOn().source()).isEqualTo(Source.UNKNOWN);
        assertThat(r.notes()).singleElement().asString().contains("retry-on-all-exceptions is not modelled yet");
    }

    @Test
    void withoutAVerifiedDefaultTheSwitchIsUnknown() {
        Val<Integer> attempts = webClient(collect("server.port: 8080", DefaultsKb.of(Map.of()))).retry().totalAttempts();
        assertThat(attempts.source()).isEqualTo(Source.UNKNOWN);
        assertThat(attempts.evidence()).contains("no verified spring-cloud-loadbalancer default");
    }

    @Test
    void restClientDoesNotRetryAndItsTimeoutDependsOnTheClasspath() {
        Layer layer = collect("server.port: 8080").layers()
                .get(new EdgeKey("api-gateway", "customers-service", "POST /owners"));
        assertThat(layer.retry().totalAttempts()).isEqualTo(
                Val.explicit(1, "RestClient (edges-hint.yaml:4): RestClient does not retry"));
        assertThat(layer.retry().perTryTimeout().source()).isEqualTo(Source.UNKNOWN);
        assertThat(layer.retry().perTryTimeout().evidence())
                .contains("httpcomponents,jetty,reactor-netty,jdk,simple", "with reactor-netty 10s");
    }

    @Test
    void entriesWithoutAClientGetNoLayer() {
        assertThat(collect("server.port: 8080").layers()).hasSize(2)
                .doesNotContainKey(new EdgeKey("api-gateway", "vets-service", "p.Other#call"));
    }

    @Test
    void invalidRetryCountIsRejected() {
        assertThatThrownBy(() -> collect("""
                spring.cloud.loadbalancer.retry:
                  enabled: true
                  max-retries-on-next-service-instance: -1
                """))
                .isInstanceOf(InvalidSpecException.class)
                .hasMessageContaining("application.yml:3")
                .hasMessageContaining("must be an integer of at least 0, got -1");
    }

    // ---- edges found in code (#37) ---------------------------------------

    private static final Set<String> SERVICES = Set.of("api-gateway", "customers-service", "vets-service");

    private static ClientCall call(String method, String host, String client, Val<Boolean> loadBalanced) {
        return call("p.C#m", method, host, client, loadBalanced, List.of());
    }

    private static ClientCall call(String where, String method, String host, String client,
            Val<Boolean> loadBalanced, List<String> resilience4j) {
        Val<String> h = host == null ? Val.unknown("C.java:9: host not resolved from uri()")
                : Val.explicit(host, "C.java:9: \"http://" + host + "/x\"");
        return new ClientCall(where, client, loadBalanced, Val.explicit(method, "C.java:9"), h, "/x", "uri()",
                resilience4j, "C.java:9");
    }

    private static final Val<Boolean> LB = Val.explicit(true, "@LoadBalanced bean at Config.java:3");

    private static HttpClientCollector.Discovered discover(EdgesHint hint, ClientCall... calls) {
        return HttpClientCollector.discover("api-gateway", List.of(calls), SERVICES, hint,
                SpringProperties.parse("server.port: 8080", "application.yml"), DefaultsKb.classpath());
    }

    @Test
    void loadBalancedWebClientRequestToAServiceIsAnEdgeWithTheWebClientLayer() {
        HttpClientCollector.Discovered d = discover(null, call("POST", "customers-service", "WebClient", LB));

        Edge e = d.edges().get(0);
        assertThat(d.edges()).hasSize(1);
        assertThat(e.from()).isEqualTo("api-gateway");
        assertThat(e.to()).isEqualTo("customers-service");
        assertThat(e.operation()).isEqualTo("POST /x");
        assertThat(e.layers()).isEmpty();
        assertThat(e.idempotent().value()).isFalse();
        assertThat(e.idempotent().source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(e.idempotent().evidence()).startsWith("POST (C.java:9: \"http://customers-service/x\")");
        assertThat(e.fanout()).isEqualTo(Val.unknown(
                "found in code at C.java:9; no edges-hint.yaml entry gives its fanout (ADR 0009)"));

        Layer layer = d.http().layerFor(e).orElseThrow();
        assertThat(layer.kind()).isEqualTo("http-client");
        assertThat(layer.retry().totalAttempts().value()).isEqualTo(1);
        assertThat(layer.retry().totalAttempts().evidence())
                .startsWith("@LoadBalanced WebClient (@LoadBalanced bean at Config.java:3): LoadBalancer retry off");
        assertThat(d.http().notes()).isEmpty();
    }

    private static final Val<Boolean> RETRY = Val.explicit(true, "pom.xml:12 (org.springframework.retry:spring-retry)");

    private static HttpClientCollector.Discovered blocking(String yml, Val<Boolean> springRetry, ClientCall... calls) {
        return HttpClientCollector.discover("api-gateway", List.of(calls), SERVICES, null,
                SpringProperties.parse(yml, "application.yml"), DefaultsKb.classpath(), c -> List.of(), springRetry);
    }

    private static Layer layer(HttpClientCollector.Discovered d, int i) {
        return d.http().layerFor(d.edges().get(i)).orElseThrow();
    }

    @Test
    void loadBalancedRestTemplateWithoutAKnownClasspathHasUnknownAttempts() {
        HttpClientCollector.Discovered d = discover(null, call("GET", "vets-service", "RestTemplate", LB));

        Layer layer = d.http().layerFor(d.edges().get(0)).orElseThrow();
        assertThat(layer.retry().totalAttempts().source()).isEqualTo(Source.UNKNOWN);
        assertThat(layer.retry().totalAttempts().evidence())
                .contains("@LoadBalanced RestTemplate", "only with spring-retry on the classpath");
        assertThat(d.http().notes()).singleElement().asString()
                .startsWith("C.java:9: p.C#m calls vets-service through a @LoadBalanced RestTemplate");
    }

    @Test
    void withSpringRetryABlockingClientRetriesGetOnTheNextInstanceAndNothingElse() { // #130
        HttpClientCollector.Discovered d = blocking("server.port: 8080", RETRY,
                call("GET", "vets-service", "RestTemplate", LB), call("POST", "customers-service", "RestClient", LB));

        RetryPolicy get = layer(d, 0).retry();
        assertThat(get.totalAttempts().value()).isEqualTo(2);
        assertThat(get.totalAttempts().source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(get.totalAttempts().evidence()).contains("(same instance 0 + 1) x (next instance 1 + 1)",
                "pom.xml:12 (org.springframework.retry:spring-retry)", "verified by oracle");
        assertThat(get.initialBackoff().value()).isEqualTo(Duration.ZERO);
        assertThat(get.jitter().value()).isFalse();
        assertThat(layer(d, 0).conditions().retried().value()).containsExactlyInAnyOrder(
                FailureClass.NOT_SENT, FailureClass.RESET, FailureClass.TIMEOUT);
        assertThat(layer(d, 0).conditions().retried().evidence()).contains("verified by oracle");
        assertThat(layer(d, 1).conditions().givesUpAs().value())
                .containsEntry(FailureClass.TIMEOUT, Set.of(FailureClass.TIMEOUT));

        RetryPolicy post = layer(d, 1).retry();
        assertThat(post.totalAttempts().value()).isEqualTo(1);
        assertThat(post.totalAttempts().evidence()).contains("retries GET only");
        assertThat(d.http().notes()).isEmpty();
    }

    @Test
    void blockingRetrySettingsAndSwitches() { // #130
        String yml = """
                spring.cloud.loadbalancer.retry:
                  retry-on-all-operations: true
                  max-retries-on-same-service-instance: 1
                  max-retries-on-next-service-instance: 2
                """;
        RetryPolicy post = layer(blocking(yml, RETRY, call("POST", "customers-service", "RestTemplate", LB)), 0)
                .retry();
        assertThat(post.totalAttempts().value()).isEqualTo(6);
        assertThat(post.totalAttempts().source()).isEqualTo(Source.EXPLICIT);

        RetryPolicy off = layer(blocking("spring.cloud.loadbalancer.retry.enabled: false", Val.unknown("not read"),
                call("GET", "vets-service", "RestTemplate", LB)), 0).retry();
        assertThat(off.totalAttempts().value()).isEqualTo(1);
        assertThat(off.totalAttempts().source()).isEqualTo(Source.EXPLICIT);

        RetryPolicy without = layer(blocking("server.port: 8080", Val.explicit(false, "classpath has no spring-retry"),
                call("GET", "vets-service", "RestTemplate", LB)), 0).retry();
        assertThat(without.totalAttempts().value()).isEqualTo(1);
        assertThat(without.totalAttempts().evidence()).contains("no spring-retry");
    }

    private static ClientCall template(ClientCallScanner.Construction built) {
        ClientCall c = call("GET", "vets-service", "RestTemplate", LB);
        return new ClientCall(c.qualifiedMethod(), c.client(), c.loadBalanced(), c.method(), c.host(), c.path(),
                c.uri(), c.resilience4j(), c.evidence(), c.handlers(), built);
    }

    @Test
    void aRestTemplateTimeoutComesFromHowItsBeanIsBuilt() { // #136
        Layer plain = layer(blocking("server.port: 8080", RETRY, template(new ClientCallScanner.Construction(
                ClientCallScanner.Construction.Kind.NEW, null, null, "new RestTemplate() at App.java:20"))), 0);
        assertThat(plain.retry().perTryTimeout().value()).isEqualTo(Durations.UNLIMITED);
        assertThat(plain.retry().perTryTimeout().source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(plain.retry().perTryTimeout().evidence()).contains("new RestTemplate() at App.java:20",
                "HttpURLConnection without connect or read timeout", "verified by oracle");
        assertThat(plain.overallTimeout().value()).isEqualTo(Durations.UNLIMITED);

        Layer timed = layer(blocking("server.port: 8080", RETRY, template(new ClientCallScanner.Construction(
                ClientCallScanner.Construction.Kind.BUILDER, Duration.ofMillis(500), Duration.ofSeconds(2),
                "builder.connectTimeout(...).readTimeout(...).build() at App.java:21"))), 0);
        assertThat(timed.retry().perTryTimeout()).isEqualTo(Val.explicit(Duration.ofMillis(2500),
                "@LoadBalanced RestTemplate (@LoadBalanced bean at Config.java:3): connect timeout 500 ms + read "
                        + "timeout 2 s given to the RestTemplateBuilder at builder.connectTimeout(...).readTimeout(...)"
                        + ".build() at App.java:21; a try with no response is given up after both "
                        + "(RestTemplateTimeoutOracleTest)"));
        // two tries (GET, spring-retry): the per-try timeout does not bound both
        assertThat(timed.retry().totalAttempts().value()).isEqualTo(2);
        assertThat(timed.overallTimeout().isKnown()).isFalse();

        Layer readOnly = layer(blocking("server.port: 8080", RETRY, template(new ClientCallScanner.Construction(
                ClientCallScanner.Construction.Kind.BUILDER, null, Duration.ofSeconds(2),
                "builder.readTimeout(...).build() at App.java:22"))), 0);
        assertThat(readOnly.retry().perTryTimeout().isKnown()).isFalse();
        assertThat(readOnly.retry().perTryTimeout().evidence()).contains("sets no connect timeout",
                "the request factory the classpath picks");

        Layer bare = layer(blocking("server.port: 8080", RETRY, template(new ClientCallScanner.Construction(
                ClientCallScanner.Construction.Kind.BUILDER, null, null, "builder.build() at App.java:23"))), 0);
        assertThat(bare.retry().perTryTimeout().evidence()).contains("sets no connect or read timeout");

        Layer unknown = layer(blocking("server.port: 8080", RETRY, call("GET", "vets-service", "RestTemplate", LB)), 0);
        assertThat(unknown.retry().perTryTimeout().evidence()).contains("how the RestTemplate is built is not known");
    }

    @Test
    void requestsThatAreNotLoadBalancedServiceCallsAreNotes() {
        HttpClientCollector.Discovered d = discover(null,
                call("GET", null, "RestClient", Val.explicit(false, "C.java:2: built in place")),
                call("GET", "customers-service", "RestClient", Val.explicit(false, "C.java:2: built in place")),
                call("GET", "billing", "WebClient", LB),
                call("GET", "api.example.com", "RestClient", Val.explicit(false, "C.java:2: built in place")),
                call("GET", "vets-service", "WebClient", Val.unknown("C.java:4: client not traced")));

        assertThat(d.edges()).isEmpty();
        assertThat(d.http().layers()).isEmpty();
        assertThat(d.http().notes()).containsExactly(
                "C.java:9: p.C#m calls GET /x through RestClient with a host computed at run time (uri()); not an edge",
                "C.java:9: p.C#m calls GET /x through RestClient on customers-service without a load balancer "
                        + "(C.java:2: built in place), so the host is resolved by DNS; not an edge",
                "C.java:9: p.C#m calls GET /x through WebClient on billing, which is not a service of this "
                        + "directory; not an edge",
                "C.java:9: p.C#m calls GET /x through WebClient on vets-service; whether it is load-balanced is "
                        + "not known (C.java:4: client not traced); not an edge");
    }

    @Test
    void requestUnderResilience4jAnnotationsNeedsAHintEntry() {
        HttpClientCollector.Discovered d = discover(null,
                call("p.C#m", "GET", "vets-service", "WebClient", LB, List.of("@Retry at C.java:7")));

        assertThat(d.edges()).isEmpty();
        assertThat(d.http().notes()).containsExactly("C.java:9: p.C#m calls GET /x through WebClient on vets-service "
                + "under @Retry at C.java:7; add an edges-hint.yaml entry for p.C#m so that its Resilience4j layer "
                + "is read; not an edge");
    }

    @Test
    void theHintWinsForTheMethodsItNamesAndDuplicatesCollapse() {
        EdgesHint hint = EdgesHint.parse("""
                service: api-gateway
                methods:
                  - { method: p.Customers#getOwner, to: customers-service }
                """, "edges-hint.yaml");
        HttpClientCollector.Discovered d = discover(hint,
                call("p.Customers#getOwner", "GET", "customers-service", "WebClient", LB, List.of()),
                call("p.Other#a", "GET", "vets-service", "WebClient", LB, List.of()),
                call("p.Other#b", "GET", "vets-service", "WebClient", LB, List.of()));

        assertThat(d.edges()).extracting(Edge::to, Edge::operation)
                .containsExactly(org.assertj.core.api.Assertions.tuple("vets-service", "GET /x"));
        assertThat(d.http().notes()).isEmpty();
    }

    // ---- request handlers as alternatives (ADR 0022) -----------------------

    private static ClientCall handled(String method, String path, String at, Map<String, String> handlers) {
        return new ClientCall("p.C#m", "WebClient", LB, Val.explicit(method, at),
                Val.explicit("customers-service", at + ": uri"), path, "uri()", List.of(), at, handlers);
    }

    @Test
    void codeEdgesReachedByHandlersAreAlternativesOfTheirHandlers() {
        HttpClientCollector.Discovered d = discover(null,
                handled("GET", "/a", "C.java:3", Map.of("Ctl#a", "Ctl.java:5")),
                handled("GET", "/b", "C.java:4", Map.of("Ctl#b", "Ctl.java:7")),
                handled("GET", "/b", "C.java:8", Map.of("Ctl#c", "Ctl.java:9")),
                handled("GET", "/c", "C.java:6", Map.of("Ctl#a", "Ctl.java:5")),
                handled("GET", "/c", "C.java:7", Map.of()));
        assertThat(d.edges()).hasSize(3);
        Edge a = d.edges().get(0);
        assertThat(a.choice()).isEqualTo(Val.explicit("requests of api-gateway",
                "C.java:3: reached from request handlers of api-gateway (ADR 0022)"));
        assertThat(a.alternatives()).isEqualTo(Val.explicit(Set.of("Ctl#a"), "Ctl#a (Ctl.java:5) may reach C.java:3"));
        Edge b = d.edges().get(1);
        assertThat(b.alternatives()).isEqualTo(Val.explicit(Set.of("Ctl#b", "Ctl#c"),
                "Ctl#b (Ctl.java:7), Ctl#c (Ctl.java:9) may reach C.java:4, C.java:8"));
        Edge c = d.edges().get(2);
        assertThat(c.operation()).isEqualTo("GET /c");
        assertThat(c.choice()).as("one request of the edge is reached by no handler").isNull();
        assertThat(c.alternatives()).isNull();
    }

    // ---- URIs chosen in branches (#137) --------------------------------------

    private static ClientCall branch(String host, String at, String branch, Map<String, String> handlers) {
        return new ClientCall("p.C#m", "WebClient", LB, Val.explicit("GET", at),
                Val.explicit(host, at + ": url"), "/x", "url", List.of(), at, handlers, null, branch);
    }

    @Test
    void branchesOfOneRequestSplitTheHandlersThatReachIt() {
        Map<String, String> a = Map.of("Ctl#a", "Ctl.java:5");
        Map<String, String> ab = Map.of("Ctl#a", "Ctl.java:5", "Ctl#b", "Ctl.java:7");
        HttpClientCollector.Discovered d = discover(null,
                branch("customers-service", "C.java:3", "url at C.java:1", ab),
                branch("vets-service", "C.java:3", "url at C.java:2", ab),
                handled("POST", "/other", "C.java:6", a));
        assertThat(d.edges()).extracting(Edge::to, e -> e.alternatives().value()).containsExactly(
                org.assertj.core.api.Assertions.tuple("customers-service",
                        Set.of("Ctl#a, url at C.java:1", "Ctl#b, url at C.java:1")),
                org.assertj.core.api.Assertions.tuple("vets-service",
                        Set.of("Ctl#a, url at C.java:2", "Ctl#b, url at C.java:2")),
                org.assertj.core.api.Assertions.tuple("customers-service",
                        Set.of("Ctl#a, url at C.java:1", "Ctl#a, url at C.java:2")));
        assertThat(d.edges().get(0).choice().value()).isEqualTo("requests of api-gateway");
        assertThat(d.edges().get(0).choice().evidence()).isEqualTo(
                "C.java:3: reached from request handlers of api-gateway (ADR 0022)");
        assertThat(d.edges().get(0).alternatives().evidence()).isEqualTo(
                "Ctl#a (Ctl.java:5), Ctl#b (Ctl.java:7) may reach C.java:3; Ctl#a, Ctl#b split by the value each URI"
                        + " chosen in branches takes (#137)");
    }

    @Test
    void twoBranchingRequestsInOneHandlerGiveEveryCombination() {
        Map<String, String> a = Map.of("Ctl#a", "Ctl.java:5");
        HttpClientCollector.Discovered d = discover(null,
                branch("customers-service", "C.java:3", "u at C.java:1", a),
                branch("vets-service", "C.java:3", "u at C.java:2", a),
                branch("customers-service", "C.java:9", "v at C.java:7", a),
                branch("vets-service", "C.java:9", "v at C.java:8", a));
        // Same host and path: the two requests to customers-service make one edge, in three of the four.
        assertThat(d.edges()).extracting(Edge::to, e -> e.alternatives().value()).containsExactly(
                org.assertj.core.api.Assertions.tuple("customers-service", Set.of(
                        "Ctl#a, u at C.java:1, v at C.java:7", "Ctl#a, u at C.java:1, v at C.java:8",
                        "Ctl#a, u at C.java:2, v at C.java:7")),
                org.assertj.core.api.Assertions.tuple("vets-service", Set.of(
                        "Ctl#a, u at C.java:1, v at C.java:8", "Ctl#a, u at C.java:2, v at C.java:7",
                        "Ctl#a, u at C.java:2, v at C.java:8")));
    }

    @Test
    void tooManyCombinationsAreSummedWithANote() {
        Map<String, String> a = Map.of("Ctl#a", "Ctl.java:5");
        List<ClientCall> calls = new java.util.ArrayList<>();
        for (int r = 0; r < 5; r++) {     // 2^5 = 32 > 16
            calls.add(branch("customers-service", "C.java:" + (10 + r), "u" + r + " at C.java:1", a));
            calls.add(branch("vets-service", "C.java:" + (10 + r), "u" + r + " at C.java:2", a));
        }
        HttpClientCollector.Discovered d = discover(null, calls.toArray(ClientCall[]::new));
        assertThat(d.edges()).allSatisfy(e -> assertThat(e.alternatives().value()).containsExactly("Ctl#a"));
        assertThat(d.http().notes()).containsExactly("api-gateway: request handler Ctl#a reaches more than 16"
                + " combinations of URIs chosen in branches (C.java:10, C.java:11, C.java:12, C.java:13, C.java:14);"
                + " its branches are summed, not alternatives (#137)");
    }

    @Test
    void branchesNoHandlerReachesAreAlternativesOfTheirOwn() {
        HttpClientCollector.Discovered d = discover(null,
                branch("customers-service", "C.java:3", "url at C.java:1", Map.of()),
                branch("vets-service", "C.java:3", "url at C.java:2", Map.of()));
        assertThat(d.edges()).allSatisfy(e -> {
            assertThat(e.choice().value()).isEqualTo("branches at C.java:3");
            assertThat(e.alternatives()).isNull();
        });
        assertThat(d.edges().get(0).choice().evidence()).isEqualTo(
                "url at C.java:1: the request at C.java:3 takes one of the values its URI is assigned (#137)");
    }

    // ---- startup callbacks (#54) ---------------------------------------------

    private static ClientCall started(String at, Map<String, String> handlers) {
        return new ClientCall("p.S#load", "WebClient", LB, Val.explicit("GET", at),
                Val.explicit("vets-service", at + ": uri"), "/vets", "uri()", List.of(), at, handlers, null, null,
                Map.of("S#started", "S.java:5 (@EventListener on ApplicationStartedEvent)"));
    }

    @Test
    void aRequestOnlyStartupCallbacksReachIsANoteNotAnEdge() {
        HttpClientCollector.Discovered d = discover(null, started("S.java:9", Map.of()));
        assertThat(d.edges()).isEmpty();
        assertThat(d.http().notes()).containsExactly("S.java:9: p.S#load calls GET /vets through WebClient on "
                + "vets-service only from startup callbacks (S#started at S.java:5 (@EventListener on "
                + "ApplicationStartedEvent)), once per start and from no request handler; not an edge (#54)");
    }

    @Test
    void aRequestAHandlerAlsoReachesStaysAnEdge() {
        HttpClientCollector.Discovered d = discover(null, started("S.java:9", Map.of("Ctl#a", "Ctl.java:5")));
        assertThat(d.edges()).singleElement().satisfies(e -> {
            assertThat(e.to()).isEqualTo("vets-service");
            assertThat(e.alternatives().value()).containsExactly("Ctl#a");
        });
        assertThat(d.http().notes()).isEmpty();
    }
}
