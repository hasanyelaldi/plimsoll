package io.github.hasanyelaldi.plimsoll.collect.oracle;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ReactorClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import reactor.netty.http.client.HttpClient;

/**
 * Oracle for the timeouts of a RestTemplate (#136): {@code new RestTemplate()} has none, and the connect and read
 * timeouts given to a {@code RestTemplateBuilder} reach the request factory it builds, whichever one it picks.
 *
 * <p>No request is sent and nothing waits: {@link HttpURLConnection} opens no socket before {@code connect()}, and
 * the Reactor Netty settings are read from the configuration the real factory holds. Private fields are read; a
 * rename makes this oracle fail, which is the point.
 */
class RestTemplateTimeoutOracleTest {

    private static final URI URI_ = URI.create("http://callee.invalid/x");

    @Test
    void newRestTemplateUsesHttpUrlConnectionWithoutConnectOrReadTimeout() throws IOException {
        RestTemplate template = new RestTemplate();
        assertThat(template.getRequestFactory()).isInstanceOf(SimpleClientHttpRequestFactory.class);
        ClientHttpRequest request = template.getRequestFactory().createRequest(URI_, HttpMethod.GET);
        HttpURLConnection connection = (HttpURLConnection) field(request, "connection");
        // 0 is "no timeout" for HttpURLConnection
        assertThat(connection.getConnectTimeout()).isZero();
        assertThat(connection.getReadTimeout()).isZero();
    }

    @Test
    void builderTimeoutsReachTheRequestFactoryItPicks() {
        RestTemplate template = new RestTemplateBuilder().connectTimeout(Duration.ofMillis(700))
                .readTimeout(Duration.ofSeconds(2)).build();
        ClientHttpRequestFactory factory = template.getRequestFactory();
        // the test classpath has Reactor Netty and neither Apache HttpComponents nor Jetty
        assertThat(factory).isInstanceOf(ReactorClientHttpRequestFactory.class);
        HttpClient client = (HttpClient) field(factory, "httpClient");
        assertThat(client.configuration().responseTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(client.configuration().options()).anySatisfy((option, value) -> {
            assertThat(option.name()).isEqualTo("CONNECT_TIMEOUT_MILLIS");
            assertThat(value).isEqualTo(700);
        });
    }

    @Test
    void builderTimeoutsReachTheJdkFactoryToo() throws IOException {
        RestTemplate template = new RestTemplateBuilder().requestFactory(SimpleClientHttpRequestFactory.class)
                .connectTimeout(Duration.ofMillis(700)).readTimeout(Duration.ofSeconds(2)).build();
        ClientHttpRequest request = template.getRequestFactory().createRequest(URI_, HttpMethod.GET);
        HttpURLConnection connection = (HttpURLConnection) field(request, "connection");
        assertThat(connection.getConnectTimeout()).isEqualTo(700);
        assertThat(connection.getReadTimeout()).isEqualTo(2000);
    }

    private static Object field(Object target, String name) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                // look in the superclass
            } catch (IllegalAccessException e) {
                throw new AssertionError(e);
            }
        }
        throw new AssertionError(target.getClass().getName() + " has no field " + name);
    }
}
