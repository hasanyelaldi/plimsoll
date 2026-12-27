package io.github.hasanyelaldi.plimsoll.collect.maven;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.hasanyelaldi.plimsoll.collect.maven.LibraryVersions.Found;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LibraryVersionsTest {

    @TempDir
    Path dir;

    private LibraryVersions read(String rootPom, String modulePom) throws IOException {
        Files.createDirectories(dir.resolve("svc"));
        if (rootPom != null) {
            Files.writeString(dir.resolve("pom.xml"), "<project>\n" + rootPom + "</project>\n");
        }
        if (modulePom != null) {
            Files.writeString(dir.resolve("svc/pom.xml"), "<project>\n" + modulePom + "</project>\n");
        }
        return LibraryVersions.read(dir, dir.resolve("svc"));
    }

    private static String gav(String tag, String group, String artifact, String version) {
        return "<" + tag + "><groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId>"
                + (version == null ? "" : "<version>" + version + "</version>") + "</" + tag + ">\n";
    }

    private static String managed(String... dependencies) {
        return "<dependencyManagement><dependencies>\n" + String.join("", dependencies)
                + "</dependencies></dependencyManagement>\n";
    }

    private static String cloud(String version) {
        return gav("dependency", "org.springframework.cloud", "spring-cloud-dependencies", version);
    }

    private static final String CHILD = gav("parent", "org.example", "root", "1");

    /** TrainTicket: Spring Boot 2.3.12 as the root's parent, Spring Cloud Hoxton.SR12 managed there. */
    @Test
    void aReleaseTrainInTheParentGivesTheVersionsOfItsLine() throws IOException {
        LibraryVersions v = read("<artifactId>root</artifactId>\n"
                + gav("parent", "org.springframework.boot", "spring-boot-starter-parent", "2.3.12.RELEASE")
                + managed(cloud("Hoxton.SR12")), CHILD
                + "<dependencies>" + gav("dependency", "org.springframework.cloud", "spring-cloud-starter-gateway", null)
                + "</dependencies>");

        Found train = new Found(List.of("2.2"), "pom.xml:5 (spring-cloud-dependencies Hoxton.SR12)");
        assertThat(v.of("spring-cloud-gateway")).contains(train);
        assertThat(v.of("spring-cloud-loadbalancer")).contains(train);
        assertThat(v.of("spring-cloud-loadbalancer-blocking")).contains(train);
        assertThat(v.of("resilience4j-retry").orElseThrow().versions()).containsExactly("1.1", "1.3", "1.7");
        assertThat(v.of("spring-web")).contains(
                new Found(List.of("5.2"), "pom.xml:3 (spring-boot-starter-parent 2.3.12.RELEASE)"));
        assertThat(v.of("istio")).isEmpty();
    }

    /** petclinic: the train's version is a property. */
    @Test
    void aTrainVersionInAPropertyIsResolvedWithBothPlaces() throws IOException {
        LibraryVersions v = read("<artifactId>root</artifactId>\n<properties>\n"
                + "<spring-cloud.version>2025.1.0</spring-cloud.version>\n</properties>\n"
                + managed(cloud("${spring-cloud.version}")), CHILD);

        assertThat(v.of("spring-cloud-gateway")).contains(new Found(List.of("5.0"),
                "pom.xml:7, pom.xml:4 (spring-cloud.version) (spring-cloud-dependencies 2025.1.0)"));
        assertThat(v.of("resilience4j-circuitbreaker").orElseThrow().minors()).containsExactly("2.3");
    }

    @Test
    void aVersionOfTheLibraryItselfWinsOverTheTrain() throws IOException {
        LibraryVersions v = read(null, managed(cloud("2025.1.0"),
                gav("dependency", "io.github.resilience4j", "resilience4j-bom", "2.2.0"))
                + "<dependencies>\n"
                + gav("dependency", "org.springframework.cloud", "spring-cloud-starter-gateway", "4.3.1")
                + "</dependencies>\n");

        assertThat(v.of("resilience4j-retry")).contains(
                new Found(List.of("2.2.0"), "svc/pom.xml:4 (resilience4j-bom)"));
        assertThat(v.of("spring-cloud-gateway").orElseThrow().minors()).containsExactly("4.3");
        assertThat(v.of("spring-cloud-circuitbreaker").orElseThrow().versions()).containsExactly("5.0");
    }

    @Test
    void theFrameworkVersionPropertyOverridesSpringBoot() throws IOException {
        LibraryVersions v = read(null,
                gav("parent", "org.springframework.boot", "spring-boot-starter-parent", "3.5.0")
                + "<properties><spring-framework.version>7.0.1</spring-framework.version></properties>");

        assertThat(v.of("spring-web").orElseThrow().versions()).containsExactly("7.0.1");
    }

    @Test
    void whatCannotBeReadIsAbsent() throws IOException {
        assertThat(read(null, null).of("spring-cloud-gateway")).isEmpty();
        for (String version : List.of("${missing}", "2025.1.0-M1", "2031.0.0")) {
            assertThat(read(null, managed(cloud(version))).of("spring-cloud-gateway")).as(version).isEmpty();
        }
    }

    /** {@code ../pom.xml} may only list modules; its management does not apply then. */
    @Test
    void aPomAboveThatIsNotTheParentIsNotRead() throws IOException {
        LibraryVersions v = read("<artifactId>aggregator</artifactId>\n" + managed(cloud("Hoxton.SR12")), CHILD);

        assertThat(v.of("spring-cloud-gateway")).isEmpty();
    }
}
