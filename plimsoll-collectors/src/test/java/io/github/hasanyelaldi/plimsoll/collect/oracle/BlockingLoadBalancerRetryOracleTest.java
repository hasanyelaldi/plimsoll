package io.github.hasanyelaldi.plimsoll.collect.oracle;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

/**
 * Oracle for Spring Cloud LoadBalancer retries on the blocking clients, a {@code @LoadBalanced RestTemplate} and a
 * {@code @LoadBalanced RestClient.Builder} (#130). Two instances of {@code backend} come from the simple discovery
 * client; the request factory under the load-balancer interceptor records every try and fails it, so the record
 * counts the tries. Unlike the WebClient filter ({@link LoadBalancerRetryOracleTest}), the blocking path retries
 * through spring-retry's {@code RetryTemplate}: without spring-retry on the classpath it makes one try. No network,
 * no waiting: the blocking retry factory sets no back-off.
 */
class BlockingLoadBalancerRetryOracleTest {

    /** Records the URI of every try and fails it with {@code error}, or answers with {@code status}. */
    static final class Backend implements ClientHttpRequestFactory {
        final List<URI> tries = new CopyOnWriteArrayList<>();
        HttpStatus status;
        IOException error = new ConnectException("Connection refused");

        @Override
        public ClientHttpRequest createRequest(URI uri, HttpMethod method) {
            return new ClientHttpRequest() {
                private final HttpHeaders headers = new HttpHeaders();
                private final Map<String, Object> attributes = new HashMap<>();

                @Override
                public ClientHttpResponse execute() throws IOException {
                    tries.add(uri);
                    if (status == null) {
                        throw error;
                    }
                    return response(status);
                }

                @Override
                public OutputStream getBody() {
                    return new ByteArrayOutputStream();
                }

                @Override
                public HttpMethod getMethod() {
                    return method;
                }

                @Override
                public URI getURI() {
                    return uri;
                }

                @Override
                public Map<String, Object> getAttributes() {
                    return attributes;
                }

                @Override
                public HttpHeaders getHeaders() {
                    return headers;
                }
            };
        }

        private static ClientHttpResponse response(HttpStatus status) {
            return new ClientHttpResponse() {
                @Override
                public HttpStatusCode getStatusCode() {
                    return status;
                }

                @Override
                public String getStatusText() {
                    return status.getReasonPhrase();
                }

                @Override
                public void close() {}

                @Override
                public InputStream getBody() {
                    return new ByteArrayInputStream(new byte[0]);
                }

                @Override
                public HttpHeaders getHeaders() {
                    return new HttpHeaders();
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class App {
        @Bean
        Backend backend() {
            return new Backend();
        }

        @Bean
        @LoadBalanced
        RestTemplate loadBalancedRestTemplate(Backend backend) {
            return new RestTemplate(backend);
        }

        @Bean
        @LoadBalanced
        RestClient.Builder loadBalancedRestClientBuilder(Backend backend) {
            return RestClient.builder().requestFactory(backend);
        }
    }

    /** Hides spring-retry, as in a project that does not have it on its classpath. */
    static final class WithoutSpringRetry extends ClassLoader {
        WithoutSpringRetry() {
            super(BlockingLoadBalancerRetryOracleTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("org.springframework.retry.")) {
                throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }
    }

    private enum Client { REST_TEMPLATE, REST_CLIENT }

    private static List<URI> tries(Client client, HttpMethod method, HttpStatus status, boolean springRetry,
            String... extraProperties) {
        SpringApplicationBuilder builder = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .properties(GatewayRetryOracleTest.GATEWAY_OFF)
                .properties(
                        "spring.main.banner-mode=off",
                        "spring.config.location=optional:classpath:none.yml",
                        "spring.cloud.compatibility-verifier.enabled=false",
                        "spring.cloud.loadbalancer.cache.enabled=false",
                        "spring.cloud.discovery.client.simple.instances.backend[0].uri=http://backend-1:8080",
                        "spring.cloud.discovery.client.simple.instances.backend[1].uri=http://backend-2:8080")
                .properties(extraProperties);
        if (!springRetry) {
            builder.resourceLoader(new DefaultResourceLoader(new WithoutSpringRetry()));
        }
        try (ConfigurableApplicationContext context = builder.run()) {
            Backend backend = context.getBean(Backend.class);
            backend.status = status;
            try {
                if (client == Client.REST_TEMPLATE) {
                    context.getBean(RestTemplate.class)
                            .exchange("http://backend/owners/1", method, null, String.class);
                } else {
                    context.getBean(RestClient.Builder.class).build()
                            .method(method).uri("http://backend/owners/1").retrieve().toBodilessEntity();
                }
            } catch (RuntimeException expected) {
                // every try fails; the record is what counts
            }
            return backend.tries;
        }
    }

    private static List<URI> tries(HttpMethod method, HttpStatus status, String... extraProperties) {
        return tries(Client.REST_TEMPLATE, method, status, true, extraProperties);
    }

    @Test
    void withSpringRetryGetTriesTheNextInstanceOnceWithoutAnyProperty() {
        List<URI> tries = tries(HttpMethod.GET, null);
        assertThat(tries).hasSize(2);
        assertThat(tries.get(0).getHost()).isNotEqualTo(tries.get(1).getHost());
    }

    @Test
    void aLoadBalancedRestClientRetriesLikeTheRestTemplate() {
        assertThat(tries(Client.REST_CLIENT, HttpMethod.GET, null, true)).hasSize(2);
        assertThat(tries(Client.REST_CLIENT, HttpMethod.POST, null, true)).hasSize(1);
    }

    @Test
    void withoutSpringRetryThereIsOneTry() {
        assertThat(tries(Client.REST_TEMPLATE, HttpMethod.GET, null, false)).hasSize(1);
        assertThat(tries(Client.REST_CLIENT, HttpMethod.GET, null, false)).hasSize(1);
    }

    @Test
    void retryDisabledGivesOneTry() {
        assertThat(tries(HttpMethod.GET, null, "spring.cloud.loadbalancer.retry.enabled=false")).hasSize(1);
    }

    /** Unlike the WebClient filter, exceptions too are retried for GET only. */
    @Test
    void exceptionsAreRetriedForGetOnly() {
        assertThat(tries(HttpMethod.POST, null)).hasSize(1);
        assertThat(tries(HttpMethod.PUT, null)).hasSize(1);
        assertThat(tries(HttpMethod.DELETE, null)).hasSize(1);
    }

    @Test
    void retryOnAllOperationsRetriesExceptionsForPost() {
        assertThat(tries(HttpMethod.POST, null, "spring.cloud.loadbalancer.retry.retry-on-all-operations=true"))
                .hasSize(2);
    }

    @Test
    void totalTriesAreSameInstanceTriesTimesNextInstanceTries() {
        assertThat(tries(HttpMethod.GET, null,
                "spring.cloud.loadbalancer.retry.max-retries-on-same-service-instance=1",
                "spring.cloud.loadbalancer.retry.max-retries-on-next-service-instance=2")).hasSize(2 * 3);
    }

    @Test
    void statusCodesAreNotRetriedByDefault() {
        assertThat(tries(HttpMethod.GET, HttpStatus.SERVICE_UNAVAILABLE)).hasSize(1);
    }

    @Test
    void retryableStatusCodesAreRetriedForGetOnly() {
        String props = "spring.cloud.loadbalancer.retry.retryable-status-codes=503";
        assertThat(tries(HttpMethod.GET, HttpStatus.SERVICE_UNAVAILABLE, props)).hasSize(2);
        assertThat(tries(HttpMethod.POST, HttpStatus.SERVICE_UNAVAILABLE, props)).hasSize(1);
    }

    private record Outcome(int tries, Throwable error) {}

    /** One GET through the load-balanced RestTemplate whose tries fail with {@code error}; what the caller gets. */
    private static Outcome call(String service, IOException error) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .properties(GatewayRetryOracleTest.GATEWAY_OFF)
                .properties(
                        "spring.main.banner-mode=off",
                        "spring.config.location=optional:classpath:none.yml",
                        "spring.cloud.compatibility-verifier.enabled=false",
                        "spring.cloud.loadbalancer.cache.enabled=false",
                        "spring.cloud.discovery.client.simple.instances.backend[0].uri=http://backend-1:8080",
                        "spring.cloud.discovery.client.simple.instances.backend[1].uri=http://backend-2:8080")
                .run()) {
            Backend backend = context.getBean(Backend.class);
            if (error != null) {
                backend.error = error;
            }
            Throwable failure = null;
            try {
                context.getBean(RestTemplate.class).getForObject("http://" + service + "/owners/1", String.class);
            } catch (RuntimeException e) {
                failure = e;
            }
            return new Outcome(backend.tries.size(), failure);
        }
    }

    // ---- failure classes (ADR 0014, #135) ---------------------------------

    /**
     * Every IOException is retried, so a blocking read timeout, a SocketTimeoutException, is retried like a refused
     * connection and a reset.
     */
    @Test
    void connectionFailuresResetsAndReadTimeoutsAreRetried() {
        assertThat(call("backend", new ConnectException("Connection refused")).tries()).isEqualTo(2);
        assertThat(call("backend", new java.net.SocketException("Connection reset")).tries()).isEqualTo(2);
        assertThat(call("backend", new java.net.SocketTimeoutException("Read timed out")).tries()).isEqualTo(2);
    }

    /** Once it gives up, the caller gets the last try's IOException inside RestTemplate's ResourceAccessException. */
    @Test
    void givingUpPassesTheLastErrorOnAsTheCause() {
        IOException last = new java.net.SocketTimeoutException("Read timed out");
        Throwable e = call("backend", last).error();
        assertThat(e).isInstanceOf(org.springframework.web.client.ResourceAccessException.class);
        assertThat(e.getCause()).isSameAs(last);
    }

    /** A service without instances: nothing is sent, and the caller gets an exception, not a 503 response. */
    @Test
    void aServiceWithoutInstancesFailsWithoutSendingAndIsNotRetried() {
        Outcome o = call("nobody", null);
        assertThat(o.tries()).isZero();
        assertThat(o.error()).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Service Instance cannot be null");
    }
}
