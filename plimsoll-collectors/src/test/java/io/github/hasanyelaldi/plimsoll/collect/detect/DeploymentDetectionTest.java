package io.github.hasanyelaldi.plimsoll.collect.detect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.github.hasanyelaldi.plimsoll.collect.spring.SpringProperties;
import io.github.hasanyelaldi.plimsoll.io.InvalidSpecException;
import io.github.hasanyelaldi.plimsoll.model.Detection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The shipped patterns for Spring Kafka, NGINX, Kong and Kubernetes kinds (#42), each with a match and a non-match. */
class DeploymentDetectionTest {

    private static final Detector DETECTOR = Detector.classpath();

    @TempDir
    Path dir;

    private Path write(String file, String text) throws IOException {
        Files.createDirectories(dir.resolve(file).getParent());
        return Files.writeString(dir.resolve(file), text);
    }

    private Detector.Deployment detect(String file, String text) throws IOException {
        return DETECTOR.detectDeployment(dir, List.of(write(file, text)), Map.of());
    }

    /** Pattern and line of every match. */
    private List<String> matches(String file, String text) throws IOException {
        Detector.Deployment d = detect(file, text);
        assertThat(d.notes()).isEmpty();
        return d.detections().stream()
                .map(m -> m.pattern() + " " + m.evidence().substring(m.evidence().lastIndexOf(':') + 1)).toList();
    }

    // --- NGINX

    @Test
    void nginxDirectivesAndAnUpstreamWithTwoServersMatch() throws IOException {
        assertThat(matches("deploy/nginx.conf", """
                # proxy_next_upstream error;
                http {
                  upstream orders {
                    server orders-1:8080;
                    server orders-2:8080 backup;
                  }
                  server {
                    location ~ "^/a{2}/;" {
                      proxy_set_header X-Id ${request_id};
                      proxy_pass http://orders;
                      proxy_next_upstream error
                          timeout;
                      proxy_next_upstream_tries 3;
                      proxy_read_timeout 5s;
                    }
                  }
                }
                """)).containsExactly("nginx-directive upstream 3", "nginx-directive proxy_next_upstream 11",
                "nginx-directive proxy_next_upstream_tries 13", "nginx-directive proxy_read_timeout 14");
    }

    @Test
    void nginxWithOneServerPerUpstreamDoesNotMatch() throws IOException {
        assertThat(matches("default.conf.template", """
                upstream orders { server orders:8080; server old:8080 down; }
                server { listen 80; }
                server { location / { proxy_pass http://orders; } }
                """)).isEmpty();
    }

    @Test
    void nginxWithRetriesSwitchedOffDoesNotMatchButAnInnerBlockThatSwitchesThemOnDoes() throws IOException {
        String upstream = "upstream o { server a; server b; }\n";
        assertThat(matches("nginx.conf", "http {\nproxy_next_upstream off;\n" + upstream + "}\n")).isEmpty();
        assertThat(matches("nginx.conf", "proxy_next_upstream_tries 1;\n" + upstream)).isEmpty();
        assertThat(matches("nginx.conf", "http {\nproxy_next_upstream off;\n" + upstream
                + "server { location / {\nproxy_next_upstream error; } }\n}\n"))
                .containsExactly("nginx-directive proxy_next_upstream 5");
        assertThat(matches("nginx.conf", "http {\n" + upstream
                + "server { location / { proxy_next_upstream off; } }\n}\n"))
                .as("off in one location only").containsExactly("nginx-directive upstream 2");
    }

    @Test
    void onlyConfFilesWithProxySettingsAreNginx() {
        assertThat(Detector.isProxyConfig("nginx.conf", "  proxy_pass http://a;\n")).isTrue();
        assertThat(Detector.isProxyConfig("application.conf", "akka { loglevel = INFO }\n")).isFalse();
        assertThat(Detector.isProxyConfig("notes.txt", "proxy_pass http://a;\n")).isFalse();
    }

    @Test
    void anUnfinishedNginxFileIsReadAsFarAsItGoes() throws IOException {
        assertThat(matches("nginx.conf", "http {\nproxy_read_timeout 5s;\nlog_format x '$a"))
                .containsExactly("nginx-directive proxy_read_timeout 2");
    }

    // --- Kong

    @Test
    void aKongServiceRetriesByDefault() throws IOException {
        assertThat(matches("kong.yml", """
                _format_version: "3.0"
                services:
                  - name: fixed
                    retries: 0
                  - name: orders
                    url: http://orders:8080
                """)).containsExactly("kong-config services.retries? 5");
        assertThat(matches("kong.yaml", """
                _format_version: "3.0"
                services:
                  - name: orders
                    retries: 2
                    read_timeout: 3000
                """)).containsExactly("kong-config services.retries? 4", "kong-config services.read_timeout 5");
    }

    @Test
    void kongWithoutRetriesOrServicesDoesNotMatch() throws IOException {
        assertThat(matches("kong.yml", """
                _format_version: "3.0"
                services:
                  - { name: orders, retries: 0 }
                """)).isEmpty();
        assertThat(matches("kong.yml", "_format_version: \"3.0\"\nconsumers: [ { username: a } ]\n")).isEmpty();
    }

    @Test
    void kongIngressMatchesOnItsProxySettings() throws IOException {
        String kind = "apiVersion: configuration.konghq.com/v1\nkind: KongIngress\n";
        assertThat(matches("k.yaml", kind + "proxy:\n  retries: 3\n  read_timeout: 1000\n")).containsExactly(
                "k8s-kind configuration.konghq.com/KongIngress#proxy.retries 4",
                "k8s-kind configuration.konghq.com/KongIngress#proxy.read_timeout 5");
        assertThat(matches("k.yaml", kind + "proxy:\n  retries: 0\nroute:\n  methods: [ GET ]\n")).isEmpty();
    }

    // --- Kubernetes kinds

    @Test
    void linkerdServiceProfileMatchesOnARetryableRouteOrATimeout() throws IOException {
        String kind = "apiVersion: linkerd.io/v1alpha2\nkind: ServiceProfile\nspec:\n  retryBudget: { ttl: 10s }\n"
                + "  routes:\n";
        assertThat(matches("sp.yaml", kind + "  - name: a\n  - name: b\n    isRetryable: true\n    timeout: 1s\n"))
                .containsExactly("k8s-kind linkerd.io/ServiceProfile#spec.routes.isRetryable 8",
                        "k8s-kind linkerd.io/ServiceProfile#spec.routes.timeout 9");
        assertThat(matches("sp.yaml", kind + "  - name: a\n    isRetryable: false\n")).isEmpty();
    }

    @Test
    void backendTrafficPolicyMatchesOnRetryTimeoutOrCircuitBreaker() throws IOException {
        String kind = "apiVersion: gateway.envoyproxy.io/v1alpha1\nkind: BackendTrafficPolicy\nspec:\n";
        String p = "k8s-kind gateway.envoyproxy.io/BackendTrafficPolicy#spec.";
        assertThat(matches("p.yaml", kind + "  retry:\n    numRetries: 5\n  timeout:\n    tcp: { connectTimeout: 1s }\n"
                + "  circuitBreaker:\n    maxConnections: 10\n"))
                .containsExactly(p + "retry 4", p + "timeout 6", p + "circuitBreaker 8");
        assertThat(matches("p.yaml", kind + "  loadBalancer: { type: Random }\n")).isEmpty();
    }

    @Test
    void theGroupMustMatchAndListsAndSeveralDocumentsAreSearched() throws IOException {
        assertThat(matches("x.yaml", "apiVersion: example.org/v1 # linkerd.io/\nkind: ServiceProfile\nspec:\n"
                + "  routes: [ { isRetryable: true } ]\n")).isEmpty();
        assertThat(matches("x.yaml", """
                apiVersion: v1
                kind: List
                items:
                  - apiVersion: linkerd.io/v1alpha2
                    kind: ServiceProfile
                    spec: { routes: [ { isRetryable: true } ] }
                ---
                apiVersion: linkerd.io/v1alpha2
                kind: ServiceProfile
                spec: { routes: [ { isRetryable: true } ] }
                """)).containsExactly("k8s-kind linkerd.io/ServiceProfile#spec.routes.isRetryable 6",
                "k8s-kind linkerd.io/ServiceProfile#spec.routes.isRetryable 10");
    }

    @Test
    void aTemplateThatNamesAKindIsANoteAndAnyOtherIsNot() throws IOException {
        Detector.Deployment d = detect("chart/sp.yaml",
                "{{- if .Values.x }}\napiVersion: linkerd.io/v1alpha2\nkind: ServiceProfile\n{{- end }}\n");
        assertThat(d.detections()).isEmpty();
        assertThat(d.notes()).containsExactly(
                "chart/sp.yaml: not searched for Linkerd ServiceProfile: not plain YAML, such as a template (#42)");
        assertThat(detect("chart/d.yaml", "{{- if .Values.x }}\napiVersion: apps/v1\nkind: Deployment\n{{- end }}\n"))
                .isEqualTo(new Detector.Deployment(List.of(), List.of()));
    }

    // --- location

    @Test
    void aFileInAModuleBelongsToItsServiceAndAnyOtherToItself() throws IOException {
        String conf = "proxy_read_timeout 5s;\n";
        List<Path> files = List.of(write("deploy/nginx.conf", conf), write("orders/docker/nginx.conf", conf));
        assertThat(DETECTOR.detectDeployment(dir, files, Map.of(dir.resolve("orders"), "orders-service")).detections())
                .extracting(Detection::service, Detection::evidence, Detection::deployment).containsExactly(
                        tuple("deploy/nginx.conf", "deploy/nginx.conf:1", true),
                        tuple("orders-service", "orders/docker/nginx.conf:1", true));
    }

    // --- Spring Kafka

    private List<Detection> java(String source) throws IOException {
        write("svc/src/main/java/a/A.java", source);
        Path module = dir.resolve("svc");
        return DETECTOR.detect(dir, module, "svc", SpringProperties.forService(dir, module));
    }

    @Test
    void springKafkaErrorHandlerAndRetryTopicsMatch() throws IOException {
        assertThat(java("""
                package a;
                import org.springframework.kafka.annotation.RetryableTopic;
                import org.springframework.kafka.listener.DefaultErrorHandler;
                class A {
                    @RetryableTopic(attempts = "4") void on(String m) {}
                    DefaultErrorHandler handler() { return null; }
                }
                """)).extracting(Detection::mechanism, Detection::evidence, Detection::deployment).containsExactly(
                tuple("Spring Kafka redelivery", "svc/src/main/java/a/A.java:5", false),
                tuple("Spring Kafka redelivery", "svc/src/main/java/a/A.java:6", false));
    }

    @Test
    void sameNamesFromAnotherPackageDoNotMatch() throws IOException {
        assertThat(java("""
                package a;
                import org.example.DefaultErrorHandler;
                import org.example.RetryableTopic;
                class A { @RetryableTopic void on(DefaultErrorHandler h) {} }
                """)).isEmpty();
    }

    @Test
    void aMalformedKindPatternIsInvalid() {
        assertThatThrownBy(() -> Detector.parse("- { mechanism: X, effect: retry, kind: k8s-kind, "
                + "pattern: ServiceProfile, source: \"https://x\" }\n", "m.yaml"))
                .isInstanceOf(InvalidSpecException.class)
                .hasMessage("m.yaml:1: malformed k8s-kind pattern 'ServiceProfile'");
    }
}
