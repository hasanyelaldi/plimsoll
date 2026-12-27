package io.github.hasanyelaldi.plimsoll.collect.kb;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.hasanyelaldi.plimsoll.collect.maven.LibraryVersions;
import io.github.hasanyelaldi.plimsoll.model.Source;
import io.github.hasanyelaldi.plimsoll.model.Val;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DefaultsKbTest {

    private static final DefaultsKb KB = DefaultsKb.of(Map.of("lib", """
            - library: lib
              versions: "1.0"
              parameter: checked
              value: 3
              unit: attempts-total
              source: https://example.org/docs
              verified_by: oracle
            - library: lib
              versions: unverified
              parameter: seed
              value: 10
              unit: attempts-total
              source: https://example.org/docs
              verified_by: none
            """));

    @Test
    void verifiedEntryBecomesALibraryDefaultWithItsSource() {
        Val<Integer> v = KB.defaultOr("lib", "checked", Integer::valueOf, "maxAttempts not configured");

        assertThat(v.source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(v.value()).isEqualTo(3);
        assertThat(v.evidence()).isEqualTo(
                "maxAttempts not configured; lib 1.0 default (verified by oracle), https://example.org/docs");
    }

    @Test
    void unverifiedSeedEntryStaysUnknown() {
        Val<Integer> v = KB.defaultOr("lib", "seed", Integer::valueOf, "x not configured");

        assertThat(v.source()).isEqualTo(Source.UNKNOWN);
        assertThat(v.evidence()).isEqualTo("x not configured; no verified lib default for seed");
    }

    @Test
    void missingLibraryOrParameterIsUnknown() {
        assertThat(KB.lookup("lib", "absent")).isEmpty();
        assertThat(KB.lookup("other", "checked")).isEmpty();
    }

    @Test
    void repositoryKnowledgeBaseIsOnTheClasspath() {
        assertThat(DefaultsKb.classpath().lookup("resilience4j-retry", "maxAttempts"))
                .map(DefaultsKb.Entry::value).contains("3");
    }

    /** A module whose POM manages the Resilience4j BOM at {@code version}. */
    private static DefaultsKb resilience4j(Path dir, String version) throws IOException {
        Files.writeString(dir.resolve("pom.xml"), """
                <project><dependencyManagement><dependencies>
                <dependency><groupId>io.github.resilience4j</groupId><artifactId>resilience4j-bom</artifactId>
                <version>%s</version></dependency>
                </dependencies></dependencyManagement></project>
                """.formatted(version));
        return DefaultsKb.classpath().forProject(LibraryVersions.read(dir, dir));
    }

    @Test
    void aDefaultCheckedOnAnotherMinorVersionKeepsItsValueAndSaysSo(@TempDir Path dir) throws IOException { // #51
        DefaultsKb kb = resilience4j(dir, "1.7.1");
        Val<Integer> v = kb.defaultOr("resilience4j-retry", "maxAttempts", Integer::valueOf, "not set");

        assertThat(v.source()).isEqualTo(Source.LIBRARY_DEFAULT);
        assertThat(v.value()).isEqualTo(3);
        assertThat(v.evidence()).startsWith("not set; resilience4j-retry 2.4.0 default (verified by oracle), https://")
                .endsWith("; the project uses resilience4j-retry 1.7.1, pom.xml:2 (resilience4j-bom)");
        assertThat(kb.otherVersions()).contains(new DefaultsKb.OtherVersion("resilience4j-retry", "2.4",
                "the project uses resilience4j-retry 1.7.1, pom.xml:2 (resilience4j-bom)"));
        assertThat(kb.givesUpAs("resilience4j-retry").evidence()).containsOnlyOnce("the project uses");
    }

    @Test
    void anotherPatchReleaseOrAnUnknownVersionSaysNothing(@TempDir Path dir) throws IOException {
        for (String version : new String[] {"2.4.9", "${unknown}"}) {
            DefaultsKb kb = resilience4j(dir, version);
            assertThat(kb.lookup("resilience4j-retry", "maxAttempts"))
                    .isEqualTo(DefaultsKb.classpath().lookup("resilience4j-retry", "maxAttempts"));
            assertThat(kb.otherVersions()).isEmpty();
        }
    }
}
