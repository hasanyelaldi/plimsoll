package io.github.hasanyelaldi.plimsoll.collect.http;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.hasanyelaldi.plimsoll.collect.http.ClientCallScanner.ClientCall;
import io.github.hasanyelaldi.plimsoll.model.Source;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.util.LinkedHashMap;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ClientCallScannerTest {

    private static final String CONFIG = """
            package p;
            import org.springframework.cloud.client.loadbalancer.LoadBalanced;
            import org.springframework.context.annotation.Bean;
            import org.springframework.web.client.RestTemplate;
            import org.springframework.web.reactive.function.client.WebClient;
            class Config {
                @Bean
                @LoadBalanced
                WebClient.Builder loadBalancedWebClientBuilder() {
                    return WebClient.builder();
                }

                @Bean
                @LoadBalanced
                RestTemplate loadBalancedRestTemplate() {
                    return new RestTemplate();
                }
            }
            """;

    private static List<ClientCall> scan(String... files) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("Config.java", CONFIG);
        for (int i = 0; i < files.length; i++) {
            sources.put("C" + i + ".java", files[i]);
        }
        return ClientCallScanner.parse(sources);
    }

    private static ClientCall only(String... files) {
        List<ClientCall> calls = scan(files);
        assertThat(calls).hasSize(1);
        return calls.get(0);
    }

    private static final String HEADER = """
            package p;
            import org.springframework.web.reactive.function.client.WebClient;
            import org.springframework.web.client.RestClient;
            import org.springframework.web.client.RestTemplate;
            """;

    @Test
    void literalUriOnAnInjectedLoadBalancedBuilder() {
        ClientCall c = only(HEADER + """
                class CustomersClient {
                    private final WebClient.Builder webClientBuilder;
                    CustomersClient(WebClient.Builder webClientBuilder) {
                        this.webClientBuilder = webClientBuilder;
                    }
                    Object getOwner(int ownerId) {
                        return webClientBuilder.build().get()
                            .uri("http://customers-service/owners/{ownerId}?full=true", ownerId)
                            .retrieve();
                    }
                }
                """);
        assertThat(c.qualifiedMethod()).isEqualTo("p.CustomersClient#getOwner");
        assertThat(c.client()).isEqualTo("WebClient");
        assertThat(c.method()).isEqualTo(Val.explicit("GET", "C0.java:11"));
        assertThat(c.host().value()).isEqualTo("customers-service");
        assertThat(c.operation()).isEqualTo("GET /owners/{ownerId}");
        assertThat(c.evidence()).isEqualTo("C0.java:11");
        assertThat(c.loadBalanced()).isEqualTo(Val.explicit(true,
                "@LoadBalanced WebClient.Builder bean at Config.java:9, injected at parameter webClientBuilder at C0.java:7"));
    }

    @Test
    void fieldInitialisedWithALiteralGivesTheHostAndNamesItsOtherAssignments() {
        ClientCall c = only(HEADER + """
                class VisitsClient {
                    private String hostname = "http://visits-service/";
                    private final WebClient.Builder webClientBuilder;
                    VisitsClient(WebClient.Builder webClientBuilder) {
                        this.webClientBuilder = webClientBuilder;
                    }
                    Object visits(String ids) {
                        return webClientBuilder.build()
                            .get()
                            .uri(hostname + "pets/visits?petId={petId}", ids)
                            .retrieve();
                    }
                    void setHostname(String hostname) {
                        this.hostname = hostname;
                    }
                }
                """);
        assertThat(c.host().value()).isEqualTo("visits-service");
        assertThat(c.host().evidence()).isEqualTo("C0.java:13: hostname + \"pets/visits?petId={petId}\" "
                + "(field hostname is also assigned at C0.java:18)");
        assertThat(c.operation()).isEqualTo("GET /pets/visits");
    }

    @Test
    void localVariableAndAWebClientFieldBuiltInTheConstructor() {
        ClientCall c = only(HEADER + """
                class VetsLoader {
                    private final WebClient webClient;
                    VetsLoader(WebClient.Builder webClientBuilder) {
                        this.webClient = webClientBuilder.build();
                    }
                    void load() {
                        String vetsHostname = "http://vets-service/";
                        webClient.get().uri(vetsHostname + "vets").retrieve();
                    }
                }
                """);
        assertThat(c.host().value()).isEqualTo("vets-service");
        assertThat(c.operation()).isEqualTo("GET /vets");
        assertThat(c.loadBalanced().value()).isTrue();
    }

    @Test
    void hostFromDiscoveryClientIsUnknown() {
        ClientCall c = only(HEADER + """
                class Ai {
                    private final RestClient restClient = RestClient.builder().build();
                    Object addOwner(Object owner) {
                        return restClient.post().uri(customersUri() + "/owners").body(owner).retrieve();
                    }
                    java.net.URI customersUri() {
                        return discoveryClient.getInstances("customers-service").get(0).getUri();
                    }
                }
                """);
        assertThat(c.client()).isEqualTo("RestClient");
        assertThat(c.method().value()).isEqualTo("POST");
        assertThat(c.host()).isEqualTo(Val.unknown("C0.java:8: host not resolved from customersUri() + \"/owners\""));
        assertThat(c.loadBalanced().value()).isFalse();
        assertThat(c.loadBalanced().evidence()).contains("built in place, without a load balancer");
    }

    @Test
    void hostOfAConcatenationThatEndsInsideTheHostIsUnknown() {
        ClientCall c = only(HEADER + """
                class C {
                    void call(WebClient webClient, String name) {
                        webClient.get().uri("http://" + name + "/x").retrieve();
                    }
                }
                """);
        assertThat(c.host().isKnown()).isFalse();
        assertThat(c.loadBalanced().source()).isEqualTo(Source.UNKNOWN);
        assertThat(c.loadBalanced().evidence()).contains("client is the parameter webClient, passed by callers");
    }

    @Test
    void restTemplateCallsGiveTheirMethodAndTheLoadBalancedBean() {
        List<ClientCall> calls = scan(HEADER + """
                import org.springframework.http.HttpMethod;
                class T {
                    private final RestTemplate restTemplate;
                    T(RestTemplate restTemplate) {
                        this.restTemplate = restTemplate;
                    }
                    void calls() {
                        restTemplate.getForObject("http://vets-service/vets", Object.class);
                        restTemplate.exchange("http://visits-service/visits/{id}", HttpMethod.DELETE, null, Object.class, 1);
                        restTemplate.postForEntity(java.net.URI.create("http://customers-service/owners"), null, Object.class);
                    }
                }
                """);
        assertThat(calls).extracting(ClientCall::client).containsOnly("RestTemplate");
        assertThat(calls).extracting(ClientCall::operation)
                .containsExactly("GET /vets", "DELETE /visits/{id}", "POST /owners");
        assertThat(calls).allSatisfy(c -> assertThat(c.loadBalanced().value()).isTrue());
    }

    @Test
    void aRestTemplateCallRecordsHowItsLoadBalancedBeanIsBuilt() { // #136
        assertThat(only(HEADER + USES_TEMPLATE).built()).isEqualTo(new ClientCallScanner.Construction(
                ClientCallScanner.Construction.Kind.NEW, null, null, "new RestTemplate() at Config.java:16"));

        assertThat(built("""
                return builder.connectTimeout(Duration.ofMillis(500)).rootUri("x")
                        .readTimeout(java.time.Duration.ofSeconds(2)).build();""")).satisfies(c -> {
            assertThat(c.kind()).isEqualTo(ClientCallScanner.Construction.Kind.BUILDER);
            assertThat(c.connect()).isEqualTo(Duration.ofMillis(500));
            assertThat(c.read()).isEqualTo(Duration.ofSeconds(2));
            assertThat(c.evidence()).endsWith(" at App.java:7");
        });
        assertThat(built("return builder.build();").kind()).isEqualTo(ClientCallScanner.Construction.Kind.BUILDER);
        assertThat(built("return builder.build();").read()).isNull();
        assertThat(built("return new RestTemplateBuilder().setReadTimeout(Duration.ofSeconds(1)).build();").read())
                .isEqualTo(Duration.ofSeconds(1));

        assertThat(built("return builder.readTimeout(Duration.ofSeconds(timeout)).build();").evidence())
                .endsWith("builder.readTimeout(Duration.ofSeconds(timeout)) is not a literal Duration");
        assertThat(built("return builder.requestFactory(F.class).readTimeout(Duration.ofSeconds(1)).build();")
                .evidence()).endsWith("requestFactory(...) sets or customizes the request factory");
        assertThat(built("return new RestTemplate(factory);").evidence())
                .endsWith("is given its own request factory");
        assertThat(built("RestTemplate t = builder.build(); t.setErrorHandler(null); return t;").evidence())
                .endsWith("is not new RestTemplate() or a builder's build()");
        assertThat(built("if (x) { return new RestTemplate(); } return builder.build();").evidence())
                .endsWith("is not a single return");

        // a RestTemplateCustomizer bean may change the request factory
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("App.java", app("return builder.readTimeout(Duration.ofSeconds(1)).build();"));
        sources.put("Custom.java", """
                package p;
                class Custom {
                    @org.springframework.context.annotation.Bean
                    org.springframework.boot.web.client.RestTemplateCustomizer customizer() { return t -> { }; }
                }
                """);
        sources.put("C0.java", HEADER + USES_TEMPLATE);
        ClientCallScanner.Construction c = ClientCallScanner.parse(sources).get(0).built();
        assertThat(c.kind()).isEqualTo(ClientCallScanner.Construction.Kind.OTHER);
        assertThat(c.evidence()).endsWith("RestTemplateCustomizer beans at Custom.java:4 may change its request "
                + "factory");
    }

    private static final String USES_TEMPLATE = """
            class T {
                @org.springframework.beans.factory.annotation.Autowired
                RestTemplate restTemplate;
                void call() {
                    restTemplate.getForObject("http://vets-service/vets", Object.class);
                }
            }
            """;

    private static String app(String body) {
        return """
                package p;
                import java.time.Duration;
                import org.springframework.web.client.RestTemplate;
                class App {
                    @org.springframework.context.annotation.Bean @org.springframework.cloud.client.loadbalancer.LoadBalanced
                    RestTemplate restTemplate(org.springframework.boot.restclient.RestTemplateBuilder builder) {
                        %s
                    }
                }
                """.formatted(body);
    }

    private static ClientCallScanner.Construction built(String body) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("App.java", app(body));
        sources.put("C0.java", HEADER + USES_TEMPLATE);
        return ClientCallScanner.parse(sources).get(0).built();
    }

    @Test
    void aHelperThatReturnsOneExpressionIsFoldedWithItsArguments() { // #55, TrainTicket getServiceUrl
        List<ClientCall> calls = scan(HEADER + """
                import org.springframework.http.HttpMethod;
                class CancelServiceImpl {
                    private final RestTemplate restTemplate;
                    CancelServiceImpl(RestTemplate restTemplate) {
                        this.restTemplate = restTemplate;
                    }
                    private String getServiceUrl(String serviceName) {
                        return "http://" + serviceName;
                    }
                    void cancel(String orderId) {
                        String order_service_url = getServiceUrl("ts-order-service");
                        restTemplate.exchange(order_service_url + "/api/v1/orderservice/order/" + orderId,
                                HttpMethod.GET, null, Object.class);
                        restTemplate.postForObject(this.getServiceUrl("ts-inside-payment-service")
                                + "/api/v1/inside_pay_service/inside_payment/drawback", null, Object.class);
                    }
                }
                """);
        assertThat(calls).extracting(c -> c.host().value(), ClientCall::operation).containsExactly(
                org.assertj.core.groups.Tuple.tuple("ts-order-service", "GET /api/v1/orderservice/order/{orderId}"),
                org.assertj.core.groups.Tuple.tuple("ts-inside-payment-service",
                        "POST /api/v1/inside_pay_service/inside_payment/drawback"));
        assertThat(calls.get(0).host().source()).isEqualTo(Source.EXPLICIT);
        assertThat(calls.get(0).host().evidence()).contains(
                "getServiceUrl(\"ts-order-service\") folded from the return of getServiceUrl at C0.java:12");
    }

    @Test
    void aUrlChosenInBranchesGivesOneRequestPerValue() { // #137, TrainTicket RebookServiceImpl
        List<ClientCall> calls = scan(HEADER + """
                import org.springframework.http.HttpMethod;
                class Rebook {
                    private final RestTemplate restTemplate;
                    Rebook(RestTemplate restTemplate) { this.restTemplate = restTemplate; }
                    private String getServiceUrl(String serviceName) { return "http://" + serviceName; }
                    void trip(String tripId) {
                        String requestUrl = "";
                        if (tripId.startsWith("G")) {
                            requestUrl = getServiceUrl("ts-travel-service") + "/api/v1/travelservice/trip_detail";
                        } else {
                            requestUrl = getServiceUrl("ts-travel2-service") + "/api/v1/travel2service/trip_detail";
                        }
                        restTemplate.exchange(requestUrl, HttpMethod.POST, null, Object.class);
                    }
                }
                """);
        assertThat(calls).extracting(c -> c.host().value(), ClientCall::operation, ClientCall::branch,
                ClientCall::evidence).containsExactly(
                org.assertj.core.groups.Tuple.tuple("ts-travel-service", "POST /api/v1/travelservice/trip_detail",
                        "requestUrl at C0.java:13", "C0.java:17"),
                org.assertj.core.groups.Tuple.tuple("ts-travel2-service", "POST /api/v1/travel2service/trip_detail",
                        "requestUrl at C0.java:15", "C0.java:17"));
        assertThat(calls.get(0).host().source()).isEqualTo(Source.EXPLICIT);
        assertThat(calls.get(0).host().evidence()).startsWith("C0.java:17: requestUrl (requestUrl = getServiceUrl(")
                .contains(" at C0.java:13;");
    }

    @Test
    void aBranchingUrlStaysUnknownWhenOneValueHasNoHost() { // #137
        List<ClientCall> calls = scan(HEADER + """
                class T {
                    private final RestTemplate restTemplate;
                    T(RestTemplate restTemplate) { this.restTemplate = restTemplate; }
                    void a(boolean b, String other) {
                        String url = "http://a-service/x";
                        if (b) { url = other; }
                        restTemplate.getForObject(url, Object.class);
                    }
                    void c(boolean b) {
                        String url = "http://c-service";
                        if (b) { url += "/y"; }
                        restTemplate.getForObject(url, Object.class);
                    }
                    void d(boolean b) {
                        String base = "http://d-service";
                        if (b) { base = "http://e-service"; }
                        String url = "";
                        if (b) { url = base + "/x"; } else { url = base + "/y"; }
                        restTemplate.getForObject(url, Object.class);
                    }
                    void f() {
                        String url = "http://f-service/x";
                        restTemplate.getForObject(url, Object.class);
                        String g = null;
                        g = "http://g-service/x";
                        restTemplate.getForObject(g, Object.class);
                    }
                }
                """);
        assertThat(calls).extracting(c -> c.host().isKnown() ? c.host().value() : "UNKNOWN", ClientCall::branch)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("UNKNOWN", null),
                        org.assertj.core.groups.Tuple.tuple("UNKNOWN", null),
                        org.assertj.core.groups.Tuple.tuple("UNKNOWN", null),
                        org.assertj.core.groups.Tuple.tuple("f-service", null),
                        org.assertj.core.groups.Tuple.tuple("g-service", "g at C0.java:29"));
        assertThat(calls.get(0).host().evidence()).endsWith("url is assigned at url at C0.java:9, url at C0.java:10"
                + " and the value at url at C0.java:10 has no host");
        assertThat(calls.get(1).host().evidence()).endsWith("is a compound assignment (+=)");
        assertThat(calls.get(2).host().evidence()).contains("depends on base, also assigned in several places");
    }

    @Test
    void onlyAOneReturnHelperOfTheClassIsFoldedAndOnlyOneLevel() { // #55
        List<ClientCall> calls = scan(HEADER + """
                class T {
                    private final RestTemplate restTemplate;
                    private final Registry registry;
                    T(RestTemplate restTemplate, Registry registry) {
                        this.restTemplate = restTemplate;
                        this.registry = registry;
                    }
                    private String url(String name) {
                        String scheme = "http://";
                        return scheme + name;
                    }
                    private String host(String name) { return "http://" + name; }
                    private String host(String name, int port) { return "http://" + name + ":" + port; }
                    private String twice(String name) { return host(name); }
                    void calls() {
                        restTemplate.getForObject(url("a-service") + "/x", Object.class);
                        restTemplate.getForObject(host("b-service") + "/x", Object.class);
                        restTemplate.getForObject(registry.host("c-service") + "/x", Object.class);
                        restTemplate.getForObject(twice("d-service") + "/x", Object.class);
                    }
                }
                """);
        // url: two statements; registry.host: another receiver; twice: a helper calling a helper.
        assertThat(calls).extracting(c -> c.host().isKnown() ? c.host().value() : "UNKNOWN")
                .containsExactly("UNKNOWN", "b-service", "UNKNOWN", "UNKNOWN");
    }

    @Test
    void injectedBuilderWithoutALoadBalancedBeanIsNotLoadBalanced() {
        ClientCall c = only(HEADER + """
                class C {
                    private final RestClient.Builder builder;
                    C(RestClient.Builder builder) {
                        this.builder = builder;
                    }
                    void call() {
                        builder.build().get().uri("http://vets-service/vets").retrieve();
                    }
                }
                """);
        assertThat(c.loadBalanced())
                .isEqualTo(Val.explicit(false, "parameter builder at C0.java:7: no @LoadBalanced RestClient.Builder bean in the module"));
    }

    @Test
    void loadBalancedInjectionPointCounts() {
        ClientCall c = only(HEADER + """
                import org.springframework.cloud.client.loadbalancer.LoadBalanced;
                class C {
                    @LoadBalanced
                    private RestClient.Builder builder;
                    void call() {
                        builder.build().get().uri("http://vets-service/vets").retrieve();
                    }
                }
                """);
        assertThat(c.loadBalanced().value()).isTrue();
        assertThat(c.loadBalanced().evidence()).contains("injection point is @LoadBalanced");
    }

    @Test
    void methodGivenAsAnExpressionIsUnknown() {
        ClientCall c = only(HEADER + """
                class C {
                    private final WebClient webClient = WebClient.create();
                    void call(org.springframework.http.HttpMethod m) {
                        webClient.method(m).uri("http://vets-service/vets").retrieve();
                    }
                }
                """);
        assertThat(c.method().isKnown()).isFalse();
        assertThat(c.operation()).isEqualTo("/vets");
    }

    @Test
    void resilience4jAnnotationsOnTheEnclosingMethodAreListed() {
        ClientCall c = only(HEADER + """
                import io.github.resilience4j.retry.annotation.Retry;
                class C {
                    private final WebClient webClient = WebClient.create();
                    @Retry(name = "vets")
                    void call() {
                        webClient.get().uri("http://vets-service/vets").retrieve();
                    }
                }
                """);
        assertThat(c.resilience4j()).containsExactly("@Retry at C0.java:8");
    }

    @Test
    void otherGetAndUriCallsAreNotRequests() {
        assertThat(scan(HEADER + """
                class C {
                    void call(java.util.Map<String, Object> map, RestTemplate restTemplate) {
                        map.get("x");
                        restTemplate.getForObject("http://vets-service/vets", Object.class);
                        java.util.Optional.of(map).get().toString();
                    }
                }
                """)).extracting(ClientCall::client).containsExactly("RestTemplate");
    }

    // ---- request handlers (ADR 0022) ---------------------------------------

    private static final String WEB = """
            package p;
            import org.springframework.web.bind.annotation.*;
            import org.springframework.web.client.RestTemplate;
            """;

    private static Map<String, Map<String, String>> handlersByUri(String... files) {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        for (ClientCall c : scan(files)) {
            out.put(c.uri(), c.handlers());
        }
        return out;
    }

    @Test
    void aRequestListsTheHandlersThatReachItThroughCallsInTheModule() {
        var h = handlersByUri(WEB + """
                @RestController
                class Plans {
                    private final Service service;
                    Plans(Service service) { this.service = service; }
                    @GetMapping("/cheapest")
                    Object cheapest(String q) { return service.cheapest(q); }
                    @PostMapping("/quickest")
                    Object quickest(String q) { return service.quickest(q); }
                    @GetMapping("/both")
                    Object both(String q) { service.cheapest(q); return service.quickest(q); }
                }
                """, WEB + """
                interface Service { Object cheapest(String q); Object quickest(String q); }
                """, WEB + """
                class ServiceImpl implements Service {
                    private final RestTemplate restTemplate;
                    ServiceImpl(RestTemplate restTemplate) { this.restTemplate = restTemplate; }
                    public Object cheapest(String q) { return plan("http://route-plan/cheapest"); }
                    public Object quickest(String q) { return restTemplate.getForObject("http://route-plan/quickest", Object.class); }
                    private Object plan(String url) { return restTemplate.postForObject(url, null, Object.class); }
                    void startup() { restTemplate.getForObject("http://route-plan/warm", Object.class); }
                }
                """);
        assertThat(h.get("url")).isEqualTo(Map.of("Plans#cheapest", "C0.java:8", "Plans#both", "C0.java:12"));
        assertThat(h.get("\"http://route-plan/quickest\"")).isEqualTo(
                Map.of("Plans#quickest", "C0.java:10", "Plans#both", "C0.java:12"));
        assertThat(h.get("\"http://route-plan/warm\"")).isEmpty();
    }

    @Test
    void anInterfaceMappingIsServedByItsImplementationAndFeignMethodsAreNotHandlers() {
        var h = handlersByUri(WEB + """
                interface Api {
                    @RequestMapping("/a")
                    Object a();
                }
                """, WEB + """
                @org.springframework.cloud.openfeign.FeignClient("other")
                interface Other {
                    @GetMapping("/b")
                    Object b();
                }
                """, WEB + """
                class Impl implements Api {
                    private final RestTemplate restTemplate;
                    Impl(RestTemplate restTemplate) { this.restTemplate = restTemplate; }
                    public Object a() { return restTemplate.getForObject("http://x/a", Object.class); }
                    public Object b() { return restTemplate.getForObject("http://x/b", Object.class); }
                }
                """);
        assertThat(h.get("\"http://x/a\"")).isEqualTo(Map.of("Api#a", "C0.java:5"));
        assertThat(h.get("\"http://x/b\"")).isEmpty();
    }

    @Test
    void callsAreMatchedByNameAndArityWhateverTheReceiverAndTooDeepReachesEverything() {
        StringBuilder chain = new StringBuilder(WEB + """
                class Deep {
                    private final RestTemplate restTemplate;
                    Deep(RestTemplate restTemplate) { this.restTemplate = restTemplate; }
                    @GetMapping("/deep") Object deep() { return m1(); }
                """);
        for (int i = 1; i <= 9; i++) {
            chain.append("    Object m").append(i).append("() { return m").append(i + 1).append("(); }\n");
        }
        chain.append("""
                    Object m10() { return restTemplate.getForObject("http://x/far", Object.class); }
                    Object alone() { return restTemplate.getForObject("http://x/alone", Object.class); }
                }
                """);
        var deep = handlersByUri(chain.toString());
        assertThat(deep.get("\"http://x/far\"")).isEqualTo(Map.of("Deep#deep", "C0.java:7"));
        assertThat(deep.get("\"http://x/alone\"")).isEqualTo(Map.of("Deep#deep", "C0.java:7"));

        var byName = handlersByUri(WEB + """
                class A {
                    private final Helper helper;
                    A(Helper helper) { this.helper = helper; }
                    @GetMapping("/a") Object a() { return helper.load(1); }
                }
                """, WEB + """
                class B {
                    private final RestTemplate restTemplate;
                    B(RestTemplate restTemplate) { this.restTemplate = restTemplate; }
                    Object load(int id) { return restTemplate.getForObject("http://x/one", Object.class); }
                    Object load(int id, int other) { return restTemplate.getForObject("http://x/two", Object.class); }
                }
                """);
        assertThat(byName.get("\"http://x/one\"")).isEqualTo(Map.of("A#a", "C0.java:7"));
        assertThat(byName.get("\"http://x/two\"")).isEmpty();
    }

    // ---- startup callbacks (#54) ---------------------------------------------

    @Test
    void requestsReachedFromStartupCallbacksListThem() {
        List<ClientCall> calls = scan(HEADER + """
                import org.springframework.boot.ApplicationRunner;
                import org.springframework.boot.CommandLineRunner;
                import org.springframework.context.ApplicationListener;
                import org.springframework.context.event.EventListener;
                class S implements CommandLineRunner, ApplicationListener<ApplicationReadyEvent> {
                    @org.springframework.beans.factory.annotation.Autowired
                    RestTemplate restTemplate;
                    @EventListener
                    void started(ApplicationStartedEvent e) { load(); }
                    @EventListener(ApplicationReadyEvent.class)
                    void ready() { restTemplate.getForObject("http://b-service/x", Object.class); }
                    @jakarta.annotation.PostConstruct
                    void init() { restTemplate.getForObject("http://c-service/x", Object.class); }
                    public void run(String... args) { restTemplate.getForObject("http://d-service/x", Object.class); }
                    public void onApplicationEvent(ApplicationReadyEvent e) {
                        restTemplate.getForObject("http://e-service/x", Object.class);
                    }
                    @org.springframework.context.annotation.Bean
                    ApplicationRunner runner() {
                        return args -> restTemplate.getForObject("http://f-service/x", Object.class);
                    }
                    @EventListener
                    void other(OrderPlacedEvent e) { restTemplate.getForObject("http://g-service/x", Object.class); }
                    private void load() { restTemplate.getForObject("http://a-service/x", Object.class); }
                }
                """);
        assertThat(calls).extracting(c -> c.host().value(), ClientCall::startup).containsExactly(
                org.assertj.core.groups.Tuple.tuple("b-service",
                        Map.of("S#ready", "C0.java:14 (@EventListener on ApplicationReadyEvent)")),
                org.assertj.core.groups.Tuple.tuple("c-service", Map.of("S#init", "C0.java:16 (@PostConstruct)")),
                org.assertj.core.groups.Tuple.tuple("d-service", Map.of("S#run", "C0.java:18 (CommandLineRunner#run)")),
                org.assertj.core.groups.Tuple.tuple("e-service",
                        Map.of("S#onApplicationEvent", "C0.java:19 (ApplicationListener<ApplicationReadyEvent>)")),
                org.assertj.core.groups.Tuple.tuple("f-service",
                        Map.of("S#runner", "C0.java:22 (@Bean ApplicationRunner)")),
                org.assertj.core.groups.Tuple.tuple("g-service", Map.of()),
                org.assertj.core.groups.Tuple.tuple("a-service",
                        Map.of("S#started", "C0.java:12 (@EventListener on ApplicationStartedEvent)")));
    }
}
