# 0025 Library versions of the project

- Status: accepted
- Date: 2026-12-26
- Issue: #51
- Amends: ADR 0003 (Provenance-carrying values plus a semantic oracle per supported library version)

## Context and problem statement

A `LIBRARY_DEFAULT` names the version it was checked against, for example `spring-cloud-gateway 5.0.0, 5.0.3`. It is
used whatever version the project runs. TrainTicket declares Spring Cloud `Hoxton.SR12`, which brings Gateway 2.2.x;
its report has 39 gateway defaults checked on 5.0.x and nothing says so. Petclinic declares `2025.1.0`, which brings
Resilience4j 2.3.0, while the knowledge base was checked on 2.4.0.

## Decision

- **Where a version comes from.** `LibraryVersions` reads the module's `pom.xml`, and `../pom.xml` when the module names
  it as its parent: a dependency of the library with its own version, then dependency management for one of its artifacts
  or its BOM, then the Spring Cloud release train or the Spring Boot version (with `spring-framework.version` as its
  override). Nothing is downloaded.
- **BOMs.** `kb/versions/boms.yaml` maps a release line to the major.minor versions it brings, each with the BOM it was
  read from. A pre-release or a line that is not listed gives no version.
- **What counts as different.** Another major.minor than every version the entry was checked against. Patch releases
  count as the same.
- **What happens then.** The value stays `LIBRARY_DEFAULT`. Its evidence names the project's version and where it is
  declared, and a note per service and library says it once. Figures and severities do not change.
- **No version, no claim.** When the version cannot be read (Gradle, no POM, an unresolved property), the evidence is
  as before.

## Considered options

- **Make the value `UNKNOWN`.** The strictest reading of principle 2. Rejected: the default may well be the
  same in both versions, and TrainTicket would lose its gateway figures without a sign that they are wrong.
- **Compare full versions.** Rejected: every project one patch release behind would get a note.
- **Resolve the POM with Maven.** Exact, but needs the network or a filled local repository. Rejected: the analysis
  reads files only.

## Consequences

- The note appears only when a marked default is in an edge from the service.
- A release line may bring several versions of a library (Resilience4j 2.1 and 2.2 in Spring Cloud 2023.0). A default is
  marked only when none of them was checked.
- The POM line is a `file:line` in the evidence, so in SARIF it can be a related location, or the primary one when no
  earlier value of the finding has a location (ADR 0013).
- Not covered: Gradle builds, version catalogs, a parent POM elsewhere than `../pom.xml`, and versions a transitive
  dependency brings. Istio and Envoy have no version in the manifests: `apiVersion: networking.istio.io/v1alpha3` does
  not say which Istio runs.
- `kb/versions/boms.yaml` needs a row for each new Spring Cloud and Spring Boot line.
