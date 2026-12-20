package io.github.hasanyelaldi.plimsoll.collect.istio;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeploymentVariantsTest {

    @TempDir
    Path dir;

    private Path write(String file, String text) throws IOException {
        Path p = dir.resolve(file);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    @Test
    void workloadsAreMatchedByNameOrAppLabelAndGroupedByDirectory() throws IOException {
        Path a = write("variants/mesh/all.yaml", """
                apiVersion: apps/v1
                kind: StatefulSet
                metadata: { name: orders }
                ---
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: pay-v1
                  labels: { app.kubernetes.io/name: payments }
                ---
                apiVersion: v1
                kind: Service
                metadata: { name: ledger }
                """);
        Path b = write("variants/plain/ledger.yaml", """
                apiVersion: apps/v1
                kind: DaemonSet
                metadata: { name: ledger-ds }
                spec: { template: { metadata: { labels: { app: ledger } } } }
                """);
        Path istio = write("variants/mesh/sub/vs.yaml", "apiVersion: networking.istio.io/v1\n");
        Path above = write("variants/mesh/dr.yaml", "apiVersion: networking.istio.io/v1\n");

        DeploymentVariants.Result r = DeploymentVariants.collect(dir, List.of(a, b), List.of(istio, above),
                Set.of("orders", "payments", "ledger"));

        assertThat(r.variants()).isEqualTo(Map.of("variants/mesh", Set.of("orders", "payments"),
                "variants/plain", Set.of("ledger")));
        // an Istio manifest in a subdirectory does not cover the variant above it
        assertThat(r.istio()).isEqualTo(Map.of("variants/mesh", List.of("variants/mesh/dr.yaml")));
        assertThat(r.outside()).isEqualTo(Map.of("ledger",
                List.of("variants/plain/ledger.yaml:3 DaemonSet ledger-ds")));
        assertThat(r.files()).containsExactly("variants/mesh/all.yaml", "variants/plain/ledger.yaml");
    }

    @Test
    void anIstioManifestAtTheRootCoversEveryVariant() throws IOException {
        Path a = write("k8s/orders.yaml", "apiVersion: apps/v1\nkind: Deployment\nmetadata: { name: orders }\n");
        Path istio = write("mesh.yaml", "apiVersion: networking.istio.io/v1\n");

        DeploymentVariants.Result r = DeploymentVariants.collect(dir, List.of(a), List.of(istio), Set.of("orders"));

        assertThat(r.istio()).containsOnlyKeys("k8s");
        assertThat(r.outside()).isEmpty();
    }

    @Test
    void withoutAVariantThatComesWithIstioNoServiceIsOutside() throws IOException {
        Path a = write("k8s/orders.yaml", "apiVersion: apps/v1\nkind: Deployment\nmetadata: { name: orders }\n");
        Path istio = write("istio/mesh.yaml", "apiVersion: networking.istio.io/v1\n");

        DeploymentVariants.Result r = DeploymentVariants.collect(dir, List.of(a), List.of(istio), Set.of("orders"));

        assertThat(r.istio()).isEmpty();
        assertThat(r.outside()).isEmpty();
        assertThat(r.notes()).isEmpty();
    }
}
