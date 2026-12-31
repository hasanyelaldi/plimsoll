# CLAUDE.md — Plimsoll

> Every ship has a Plimsoll line. Your service graph should too.

Plimsoll finds where retry, timeout and circuit-breaker settings across a service graph go past safe limits. It computes this from real configuration (code, Spring YAML, Istio manifests), not from hand-written models. Later it will answer performance what-if questions on the same graph. Its reports are meant to be attached to ADRs as evidence.

Status: v0.5.0 (22 Dec 2026), started 14 Oct 2026. License: Apache-2.0.

## Conventions

- Code, identifiers, comments, commit messages, docs and issues are in English.
- Keep each change small, runnable and tied to one issue.
- Before a change that touches more than 3 files or adds a dependency, propose a short plan and wait for approval.
- Stay inside the current milestone. New ideas become issues labelled `later` instead of code.
- Only contribute code you have the right to release under Apache-2.0.

## Non-negotiable principles

1. **The deterministic core computes; LLMs only propose.** Every number in a report (×27 amplification, a timeout budget) comes from code in `plimsoll-core`. No LLM calls in the core, the analyzers or the tests.
2. **Every value carries provenance.** `EXPLICIT` (from config, with `file:line`), `LIBRARY_DEFAULT` (library, version, doc URL), `INFERRED` (an LLM proposal, never used silently), `OBSERVED` (counted in traces, `<file>:<line> (trace …, span …)`; a sample, never a bound, never in a graph field, ADR 0020) or `UNKNOWN`. Never invent a library default: if the knowledge base has no sourced entry, the value is `UNKNOWN`.
3. **Library semantics are tested against the real library.** Before encoding how a library behaves (attempt counting, decorator order, timeouts), write an oracle test that runs the real library in test scope and asserts that behaviour.
4. **Findings explain themselves.** Each finding lists the values it used and where each one came from.
5. **Deterministic output.** Same input, byte-identical report. No timestamps or unordered collections in output; sort by severity, then rule id, then location.

## Stack and commands

Java 21, Maven multi-module build with the Maven Wrapper (`./mvnw`). All versions live as `<properties>` in the parent `pom.xml` and are managed in `<dependencyManagement>` / `<pluginManagement>`; child POMs never repeat a version.
Libraries: picocli, Jackson (YAML, JSON), JGraphT, JavaParser (collectors), JUnit 5, AssertJ, jqwik, networknt json-schema-validator (test scope, SARIF schema check). Resilience4j is a **test-scope** dependency only, for oracle tests, with its version in the `resilience4j.version` property so CI can run a version matrix; so are Spring AI retry and Spring AI's OpenAI model with the OpenAI Java SDK (`spring-ai.version`, 2.0.x because 2.1 needs Spring Boot 4.2), and spring-retry (`spring-retry.version`, for the blocking LoadBalancer oracle). Use the latest stable versions. Ask before adding anything else.

The CLI module builds a single executable jar (`maven-shade-plugin`, `Main-Class` set, `finalName` = `plimsoll`).

```bash
./mvnw verify                                   # compile + all tests (run before every commit)
./mvnw test                                     # tests only
./mvnw -pl plimsoll-core test -Dtest=AmplificationTest   # one test class
./mvnw -q -DskipTests package && java -jar plimsoll-cli/target/plimsoll.jar analyze examples/checkout.yaml
./mvnw test -Dresilience4j.version=<x.y.z>      # oracle tests against another Resilience4j version
java -jar plimsoll-cli/target/plimsoll.jar analyze <dir> --effective <service>=<configprops.json> --effective <service>=<envoy-config_dump.json>   # ADR 0016
java -jar plimsoll-cli/target/plimsoll.jar analyze <spec-or-dir> --traces <otlp.json>   # ADR 0020
```

CI (GitHub Actions): `./mvnw -B verify` on every push and pull request, on Java 21. Publishing to Maven Central (at the v0.1 release, not before) uses Sonatype's Central Portal with its Maven plugin.

## Layout

```
pom.xml           parent POM: modules, versions, plugin management
plimsoll-core/    model, normalization, engine (effective policy), analysis (rules), io (spec loading)
plimsoll-collectors/  read real config into the model: Spring Boot properties, Resilience4j (application.yml + annotations, edges-hint.yaml; `@CircuitBreaker` becomes the layer's breaker, ADR 0015), HTTP clients (`client:` in edges-hint.yaml, Spring Cloud LoadBalancer retries; `ClientCallScanner` turns WebClient / RestClient / RestTemplate requests on `@LoadBalanced` clients to a known service into edges, #37, alternatives of the request handlers (`@*Mapping` methods) that reach them, ADR 0022, a URI local assigned in branches one edge per value, the handlers split per value, ADR 0023, a request only startup callbacks (`@EventListener` on `Application*Event`, `@PostConstruct`, runners) reach a note, #54; `BreakerCallScanner` + `WrappedCalls` put a reactive Spring Cloud CircuitBreaker `run` around them as a one-try `resilience4j` layer, #18, also on hinted edges, where `circuitBreaker:` in edges-hint.yaml names one the scanner cannot follow, #98), Istio (VirtualService, DestinationRule manifests; MeshConfig `defaultHttpRetryPolicy` from the `istio` ConfigMap, an IstioOperator or Helm `meshConfig` values applies to routes without `retries`; mesh `HTTPRoute`s as Istio converts them, ADR 0018; `DataPlane` reads sidecar / ambient / waypoint labels of namespaces, workloads and Services, ADR 0017), Spring Cloud Gateway (routes to `lb://` services and their `Retry` filters become edges; a route's first `CircuitBreaker` filter becomes its breaker, its settings and TimeLimiter from Spring Cloud CircuitBreaker via `CustomizerScanner` and `SpringCloudCircuitBreakers` in `…collect.circuitbreaker`, #18); Spring AI (`…collect.springai`: `SpringAiCollector` turns an OpenAI model starter in `pom.xml` at a `RetryTemplate` version into an edge to the external service `openai` with a `spring-ai` layer, ADR 0019, #19; `OpenAiSdk` gives the layer from 2.0.0-M5 on, #108); `GraphAssembler` merges them onto edges, layers outermost first (resilience4j, http-client, istio); `ServiceAssembler` builds the services (deadline, entry) per ADR 0009; `ProjectCollector` finds the service modules (a hint, a Spring config file, or code with a Spring Boot application, #50) and Istio manifests of a directory and runs all of the above; with `--effective <service>=<file>` dumps (ADR 0016, `…collect.effective`: `ConfigPropsDump` reads `/actuator/configprops`, `EnvoyRouteDump` a sidecar's Envoy `config_dump` (its outbound routes become the istio layer of the edges from that service), `EffectiveDiff` compares the declared and the running graph) it runs twice and reports the differences as PLM-C2; with `--traces <file>` (ADR 0020, `…collect.otel`: `OtlpSpans` reads OTLP JSON, `TraceCalls` turns client spans with a server span of another graph service under them (spans of other names passed through), or with no server span an endpoint only that service served (ADR 0021), into `ObservedCall`s with the request of their caller and the request the system served, notes and the Traces read part of Coverage) the calls are compared with the graph as PLM-C3 and PLM-C4 (`ObservedFigures` in the core counts them per request)
plimsoll-cli/     picocli entry point: `plimsoll analyze <spec-or-dir>` (a directory is collected; a Coverage section lists the files read per service, the layer kinds searched and found per edge, and the configuration it did not read (config imports and config server, profile documents and activations, other config files, placeholders under collected prefixes) under Sources not read; then collector notes sorted in a Notes section; several repositories are analysed by checking them out side by side under one directory, ADR 0010)
examples/         hand-written specs; checkout.yaml is the canonical demo and acceptance test
findings/         runs on real testbeds (pinned commit, generated report, hand check, gaps); petclinic.md for #9, trainticket.md for #28
docs/adr/         decisions in MADR format (0001–0025 below)
kb/defaults/      library defaults knowledge base, one YAML file per library
kb/versions/      library versions each Spring Cloud and Spring Boot line brings (ADR 0025); read by `LibraryVersions` in `…collect.maven`
kb/detectors/     patterns of mechanisms no collector models (PLM-C1); `Detector` in `…collect.detect`
```

Base package: `io.github.hasanyelaldi.plimsoll`. Collectors live in `plimsoll-collectors` (package `…plimsoll.collect`); its differential oracles bind the same fixture with real Spring Boot. With Istio manifests given, every edge gets an Istio layer unless data plane labels show that no proxy applying HTTP policy is on it (ADR 0017) or, without labels, the caller is deployed only by deployment variants (directories of workload manifests) without an Istio manifest while another variant has one (ADR 0024, `DeploymentVariants`); a host with several HTTP routes keeps the fields they agree on, the rest is `UNKNOWN`. Maven coordinates: `io.github.hasanyelaldi:plimsoll-core`, `plimsoll-collectors`, `plimsoll-cli`.

## Domain model

```java
enum Source { EXPLICIT, LIBRARY_DEFAULT, INFERRED, OBSERVED, UNKNOWN }
record Val<T>(T value, Source source, String evidence) {}   // evidence: file:line or doc URL

record RetryPolicy(Val<Integer> totalAttempts,              // always counts the first call
                   Val<Duration> perTryTimeout,
                   Val<Duration> initialBackoff, Val<Double> multiplier, Val<Duration> maxBackoff,
                   Val<Boolean> jitter, Val<Set<String>> retryOn) {}
record Layer(String kind, RetryPolicy retry, Val<Duration> overallTimeout,
             RetryConditions conditions, CircuitBreaker breaker) {}  // kind: resilience4j | spring-cloud-gateway | istio | http-client | spring-ai | generic; breaker: null = none
record CircuitBreaker(Val<String> name, Val<Position> position,             // WRAPS_ALL_TRIES | EACH_TRY, relative to the layer's retry (ADR 0015)
                      Val<Double> failureRateThreshold, Val<WindowType> slidingWindowType, Val<Integer> slidingWindowSize,
                      Val<Integer> minimumNumberOfCalls, Val<Duration> waitDurationInOpenState) {}
record RetryConditions(Val<Set<FailureClass>> retried,                      // UNKNOWN = every class (ADR 0014)
                       Val<Map<FailureClass, Set<FailureClass>>> givesUpAs) {}  // absent key = passed on as is
record Edge(String from, String to, String operation, Val<Boolean> idempotent,
            Val<Integer> fanout, List<Layer> layers, Val<String> choice,       // layers: outermost first; choice: null or the routing decision it is an alternative of (ADR 0012)
            Val<Set<String>> alternatives) {}                                   // null: an alternative of its own; else the alternatives of the choice it is in (ADR 0022)
record Service(String name, Val<Duration> deadline, boolean entry, boolean external) {}  // external: outside the system, never an entry, no outgoing edges (ADR 0019)
record ServiceGraph(Map<String, Service> services, List<Edge> edges) {}
```

Normalize attempt counts at the boundary. This mismatch is the first thing the tool must get right:

| Source | Field | Meaning | `totalAttempts` |
| --- | --- | --- | --- |
| Resilience4j Retry | `maxAttempts` | includes the initial call (default 3, `waitDuration` 500 ms) | `maxAttempts` |
| Istio VirtualService | `retries.attempts` | retries only | `attempts + 1` |
| HTTPRoute (Gateway API) as Istio converts it (ADR 0018) | `retry.attempts` | retries only; absent is `UNKNOWN` (2 in Istio, 1 by the Gateway API 1.7 CRD) | `attempts + 1` |
| Spring Cloud Gateway `Retry` filter | `retries` | retries only (default 3, GET, 5XX, no backoff) | `retries + 1` |
| Spring Cloud LoadBalancer (`@LoadBalanced` WebClient) | `max-retries-on-same-service-instance`, `max-retries-on-next-service-instance` | retries only; off unless `retry.enabled: true` is set | `(same + 1) × (next + 1)` |
| Spring Cloud LoadBalancer (`@LoadBalanced` RestTemplate / RestClient, #130) | same two properties | retries only; only with spring-retry on the classpath, then on by default; GET only unless `retry-on-all-operations`; no backoff | `(same + 1) × (next + 1)` for GET, else 1 |
| Envoy route in a sidecar `config_dump` (ADR 0016) | `retry_policy.num_retries` | retries only (default 1); no `retry_policy` is one try | `num_retries + 1` |
| Spring AI 2.x `RetryTemplate` (`spring.ai.retry`) | `max-attempts` | retries only: Spring AI passes it to Framework 7 `maxRetries` (default 10, 11 tries) | `max-attempts + 1` |
| Spring AI 2.0.0-M5+ on the OpenAI Java SDK (`spring.ai.openai[.chat]`, #108) | `max-retries` | retries only (Spring AI's default 3, 4 tries; the SDK's own is 2) | `max-retries + 1` |
| Hand-written `generic` layer | `totalAttempts` | as named | value |

The Resilience4j row is checked by `RetryAttemptCountingOracleTest`; the Spring AI rows by `SpringAiRetryOracleTest` (2.0.3 and 2.0.0-M1) and `SpringAiOpenAiSdkOracleTest` (2.0.3, openai-java 4.101.0); the Istio row against the v1.31 reference (`kb/defaults/istio.yaml`); the LoadBalancer rows by `LoadBalancerRetryOracleTest` and `BlockingLoadBalancerRetryOracleTest` (exceptions are retried for every HTTP method, status codes for GET only). The Gateway row is checked by `GatewayRetryOracleTest` against the real gateway 5.0.3 (`statuses` adds to the default `series`); it also shows that filters run in list order, so a `CircuitBreaker` listed before `Retry` wraps all tries, and that a TimeLimiter timeout is never retried (the breaker answers 504).

## Analyzer rules (v0.1)

Rule ids `PLM-A1` … `PLM-A5`, plus `PLM-C1` … `PLM-C4` for coverage. Severities: `ERROR`, `WARN`, `INFO`.

- **A1 Amplification.** Upper bound, assuming every try fails and failure propagates upward (fail-close). For each entry `s`, in topological order: `L(s) = 1`, `L(v) = Σ over edges u→v of L(u) × E(u→v) × fanout(u→v)`, where `E` is the product of `totalAttempts` across the edge's layers. Diamonds are handled by the sum. Edges from one service with the same `choice` are alternatives (ADR 0012): per target `v`, `R_v(u)` sums the edges without a choice and adds, per choice, the max over its edges of `E × fanout × R_v(to)`; `L(v) = max over entries of R_v(s)`. Without choices this is the sum. An alternative may hold several edges (ADR 0022): an edge with `alternatives` counts in each one it names, the max is over alternatives of the sum within each, and the detail names the largest. Report `L(v)` per service; `ERROR` if above the limit (default 10, `--max-amp`). A cycle reachable from an entry gives `ERROR UNBOUNDED`, and the analysis still terminates. Per failure class (ADR 0014): `L_c(v)` uses `E_c`, the tries for a failure of class `c` at `v`; shown when every layer into `v` has known conditions (a layer that tries once needs only its translation) and some class is below `L(v)`; the severity stays on `L(v)`.
- **A2a Retry budget exceeds the caller's deadline.** `W_k = k × perTry + Σ_{j=1..k-1} min(initial × multiplier^(j-1), maxBackoff)`. If `W_n > deadline(caller)`: `WARN`, "only k of n tries fit", where k is the largest with `W_k ≤ deadline`. With only `perTry` unknown, the backoff alone is a lower bound (#112): `WARN` "at most k of n tries fit" when it already exceeds the deadline, `depends-on-unknown`; otherwise `INFO`.
- **A2b Abandoned work.** `deadline(callee) > perTry(edge)`: the caller gives up while the callee keeps working. `WARN` if the edge retries, `INFO` otherwise.
- **A3 Retry on a non-idempotent edge.** `ERROR`; `INFO` when only `not-sent` failures are retried; the tries are the most over the other classes, named when every layer's conditions are known (ADR 0014).
- **A4 Backoff hygiene.** Retries with zero backoff: `WARN`. Retries without jitter: `INFO`.
- **A5 Layered retries.** One edge with ≥ 2 layers where `totalAttempts > 1`: `WARN`. One path with retries on ≥ 2 edges: `WARN`.
- **C2 Declared configuration differs from what runs** (ADR 0016). A setting read from a dump of the running environment (`--effective <service>=<file>`: `/actuator/configprops`, Envoy `config_dump`; one of each per service) that differs from the declared value (or from the default the analysis would use): `WARN`, one finding per service and setting, both values with their evidence. The effective value is the one in the graph.
- **C3 Observed call not in the graph** (ADR 0020). A call A→B in traces given with `--traces <file>` (OTLP JSON) with no edge A→B in the graph: `WARN`, one finding per pair, with the number of calls and the first three spans in (trace id, span id) order. A graph edge no trace shows is a note. Calls never go into the graph.
- **C4 Observed more than the graph allows** (ADR 0020). Tries per request: the calls A→B in one request of A (its nearest server span above the client span). Observed amplification: the calls at v in one request the system served (the outermost server span of a graph service above). Each is the most over the requests, with the first call of the first such request as evidence. `WARN` when tries per request exceed `Σ E × fanout` of the edges A→B (the most of each choice) with every attempt count and fanout known, or when observed amplification exceeds a known, finite `L(v)`. A1 keeps figure and severity; its detail adds "observed up to ×n" at v and, for an edge into v with `UNKNOWN` fanout, "observed up to k tries per request on u→v".
- **C1 Mechanism detected but not modelled.** A retry, timeout or breaker mechanism no collector models, found by the patterns in `kb/detectors/mechanisms.yaml` (dependency, annotation, type, call, config key, Kubernetes kind, NGINX directive, Kong config; each with a doc link): `WARN`, one finding per service and mechanism, every match with `file:line`. A proxy or mesh file outside every service module is its own location (#42). Only collected directories produce it, so hand-written specs never do.

Unknown inputs: compute with what is known, tag the finding `depends-on-unknown` and name the unknown value. Never substitute a guess.

Exit codes: `0` no finding at or above `--fail-on` (default `ERROR`), `1` otherwise, `2` invalid input.

## Spec format and acceptance test

Durations are strings (`300ms`, `1s`); `perTryTimeout` and `overallTimeout` also take `unlimited` for a timeout that does not exist (ADR 0011). In a hand-written spec an absent `multiplier` means fixed backoff (1.0) and an absent `fanout` means 1; any other absent field is `UNKNOWN`. An edge may say `choice: <name>`: edges from one service with the same choice are alternatives (ADR 0012); with `alternatives: [a, b]` it belongs to those alternatives of its choice (ADR 0022). A layer's `retryOn` lists failure classes (ADR 0014); absent means every class. A layer may have a `circuitBreaker` (ADR 0015); the report lists it, no rule reads it. A service may say `external: true` (ADR 0019): A1 counts it against the same limit, A2b skips it unless it has a deadline.

In a collected graph (ADR 0009): `deadline` comes only from `deadline:` in the service's own `edges-hint.yaml`, never from its callers' or its own outbound timeouts, else `UNKNOWN`; a Spring Cloud Gateway with routes is an entry unless its hint says `entry: false`; `fanout` comes from the hint method entry, else `UNKNOWN` (A1 counts it as 1 and tags `depends-on-unknown`), and a gateway route has fanout 1.

```yaml
# examples/checkout.yaml
services:
  gateway:  { entry: true, deadline: 3s }
  orders:   { deadline: 2s }
  payments: { deadline: 2s }
  ledger:   { deadline: 500ms }
edges:
  - { from: gateway,  to: orders,
      layers: [ { kind: resilience4j, maxAttempts: 3, perTryTimeout: 1s,    backoff: 100ms, jitter: false } ] }
  - { from: orders,   to: payments, idempotent: false,
      layers: [ { kind: istio,        attempts: 2,    perTryTimeout: 800ms, backoff: 25ms,  jitter: true } ] }
  - { from: payments, to: ledger,
      layers: [ { kind: resilience4j, maxAttempts: 3, perTryTimeout: 300ms, backoff: 0ms,   jitter: false } ] }
```

`plimsoll analyze examples/checkout.yaml` must report exactly:

| Rule | Location | Severity | Detail |
| --- | --- | --- | --- |
| A1 | ledger | ERROR | ×27 (orders ×3, payments ×9), limit 10 |
| A3 | orders→payments | ERROR | non-idempotent call retried, 3 tries |
| A2a | gateway→orders | WARN | budget 3.2 s > deadline 3 s, 2 of 3 tries fit |
| A2a | orders→payments | WARN | budget 2.45 s > deadline 2 s, 2 of 3 tries fit |
| A2b | gateway→orders | WARN | callee deadline 2 s > per-try 1 s |
| A2b | orders→payments | WARN | callee deadline 2 s > per-try 800 ms |
| A2b | payments→ledger | WARN | callee deadline 500 ms > per-try 300 ms |
| A4 | payments→ledger | WARN | zero backoff |
| A5 | gateway→orders→payments→ledger | WARN | retries on 3 edges of one path |
| A4 | gateway→orders | INFO | no jitter |
| A4 | payments→ledger | INFO | no jitter |

After the findings, a Coverage section says `Source: hand-written spec; every layer is taken as written, nothing was collected`. Summary line: `2 error, 7 warn, 2 info`. Exit code 1.

## Testing

- Every rule gets positive, negative and edge-case tests. Required cases: single edge ×3; three-hop chain ×27; Istio `attempts: 2` → 3 total; diamond (A→B→D, A→C→D) sums both paths; cycle → `UNBOUNDED` and terminates; Resilience4j 3 × Istio 3 on one edge → ×12 plus A5; budget overflow → "2 of 3 fit"; non-idempotent retry → `ERROR`; an `UNKNOWN` value shows as `UNKNOWN` in the report.
- Property test (jqwik): the amplification of a chain equals the product of its attempts.
- Oracle tests live in `plimsoll-core/src/test/java/.../oracle`. They run real Resilience4j with a failing supplier and count calls; use a fake clock or zero waits, never real sleeps.
- No network, no LLM, no sleeping in tests.

## Current milestone: v0.6

v0.1.0 was released on 8 Nov 2026. v0.2 brought Plimsoll in CI (SARIF #75, GitHub Action #76); its remaining issues (#26, #40) stay parked. v0.3 brought OpenTelemetry trace ingestion (#114, ADR 0020), v0.4 counted tries that never reached the callee (#119, ADR 0021) and dropped database and broker spans as calls (#120). v0.5 was collector accuracy on real repositories (ADRs 0022–0024). v0.6 starts with #51: say when a default was checked against another library version than the project uses. [v0.6 milestone](https://github.com/hasanyelaldi/plimsoll/milestone/6).

Out of scope until the maintainer says otherwise: the LLM layer, an HTML report, Linkerd, queue consumers, cloud SDKs, the dynamic fault-injection harness, performance what-if (module 2).

## Defaults knowledge base

`kb/defaults/<library>.yaml`, one entry per parameter:

```yaml
- library: resilience4j-retry
  versions: unverified
  parameter: maxAttempts
  value: 3
  unit: attempts-total
  source: https://resilience4j.readme.io/docs/retry
  verified_by: none        # doc | source | oracle | none
```

Seed entries, all `verified_by: none` until checked against primary sources:

- Resilience4j Retry: `maxAttempts` 3 (includes the first call), `waitDuration` 500 ms.
- Spring Cloud Gateway Retry: `retries` 3 (retries only), series 5XX, methods GET, `IOException` and `TimeoutException`, backoff and jitter disabled, timeout unlimited.
- Istio: default policy of 2 retries on `connect-failure,refused-stream,unavailable,cancelled`, 25 ms base interval (checked against the v1.31 reference).
- Spring AI (`kb/defaults/spring-ai.yaml`, oracle): `spring.ai.retry.max-attempts` 10 retries (11 tries), initial backoff 2 s, multiplier 5, max backoff 3 min, no jitter.
- Spring AI on the OpenAI Java SDK (`kb/defaults/spring-ai-openai.yaml`, oracle on 2.0.3): `max-retries` 3 (4 tries), 60 s per try, backoff 500 ms ×2 up to 8 s with jitter.

## Decisions (docs/adr, MADR)

- 0001 Java 21 + Maven; Python only for empirical-study analysis notebooks. Maven over Gradle because Sonatype has no official Gradle plugin for the Central Portal, and Maven Central download numbers are adoption evidence.
- 0002 LLM proposes, deterministic core computes; no LLM before month 4, and only with a measured gold set.
- 0003 Provenance-carrying values plus a semantic oracle per supported library version.
- 0004 v0.1 scope: Resilience4j + Istio + one HTTP client.
- 0005 Testbeds: spring-petclinic-microservices (primary), TrainTicket (secondary).
- 0006 Apache-2.0, developed in the open; name Plimsoll (after the load line marking a ship's safe limit).
- 0007 Positioning: the novelty is extraction from real config, verified semantics and measurement, not the graph math.
- 0008 HTTP method idempotency (RFC 9110) is a `LIBRARY_DEFAULT`.
- 0009 Deadline, entry and fanout in collected graphs.
- 0010 Several repositories: check them out side by side and analyse the parent directory; fragments + merge parked (#40).
- 0011 An absent timeout is the known value `unlimited` (sourced), not `UNKNOWN`; A2a: 0 of n tries fit, A2b: no finding.
- 0012 Alternative edges (`Edge.choice`, gateway routes): A1 takes the max within a choice, the sum across; edges sharing `from→to` are located with their operation.
- 0013 SARIF locations: a finding is placed at the first `file:line` in its values' evidence (EXPLICIT first), the rest are related locations; without one, line 1 of the spec or of the service's first file read; paths relative to `SRCROOT`.
- 0014 Failure classes and retry conditions: each layer's `retryOn` maps (sourced KB, oracles) to failure classes (`not-sent`, `reset`, `timeout`, statuses); Istio turns connection failure/reset into 503 and per-try timeout into 504; across services the class is unknown. A1 keeps its bound and adds per-class figures when every condition is known; A3 is `INFO` when only `not-sent` is retried.
- 0015 Circuit breakers in the model: a `Layer` may carry a `CircuitBreaker` (Resilience4j fields, each a `Val`) and its position relative to the layer's own retry (`wraps-all-tries` | `each-try`); listed in the report, read by no rule yet; Istio `outlierDetection` is not a breaker.
- 0016 Effective configuration inputs: dumps from a running environment (`--effective <service>=<file>`, no network) replace declared values in the graph (`EXPLICIT`, `<dump>:<line> (<JSON pointer>)`); each difference is PLM-C2 `WARN`; MeshConfig `defaultHttpRetryPolicy` is read statically from manifests.
- 0017 Istio data plane mode: namespace, workload and Service labels give each caller's mode (sidecar, ambient, none, `UNKNOWN`) and each callee's waypoint; no Istio layer for a caller without a proxy or an ambient caller to a callee without a waypoint; unknown keeps the layer with a note; no labels anywhere changes nothing.
- 0018 Mesh HTTPRoutes (Service parents) are read as Istio converts them, only when Istio manifests or data plane labels are there; `retry` without `attempts` is `UNKNOWN` (its default depends on the Gateway API CRDs); a VirtualService or a mesh default next to them is a candidate under the several-routes rule.
- 0019 External callees (`Service.external`, spec `external: true`): outside the system, never an entry, no outgoing edges, deadline `UNKNOWN` unless a spec gives one; A1 counts them against the same limit (detail `external callee`), A2b gives no finding for one without a deadline.
- 0020 Traces as an input (`--traces <file>`, OTLP JSON, no network): observed calls are compared with the configured graph, never put into it; new `Source.OBSERVED` (a sample, never a bound; evidence `<file>:<line> (trace …, span …)`); a call is a client span in A with the nearest server span of a graph service B ≠ A under it (proxy spans passed through); figures are the max over requests of tries per request on an edge and of observed amplification; PLM-C3 observed call not in the graph, PLM-C4 observed more than the graph allows; A1 keeps its bound and adds "observed up to ×n".
- 0021 Tries that did not reach the callee (#119): a client span with no server span under it and no service in its `server.address` is a call to B when its endpoint (`server.address:server.port`, else the scheme's default port) is one that server spans of B, and of no other graph service, were served at in the files read; it counts in tries per request and in observed amplification; an endpoint of several services is ambiguous, a note.
- 0022 Request handlers as alternatives (#131): `Edge.alternatives` groups the edges of a choice; A1 takes the max over alternatives of the sum within each; a module's request handlers (`@*Mapping` methods) and a name-based call graph place code edges in the alternatives of `requests of <service>`, a gateway's routes join that choice (#58); edges no handler reaches are summed as before.
- 0023 Hosts chosen in branches (#137): a URI local assigned in its method gives one request per value (initializer unless `""`/`null`, each assignment) when every value folds to a host; each handler reaching it becomes one alternative per value (per combination, at most 16, else summed with a note); no handler: choice `branches at <file:line>`.
- 0024 Deployment variants (#49): a directory of workload manifests is a variant, with Istio when an Istio manifest is in it or above; when one variant has Istio, a caller deployed only by variants without it gets no Istio layer (note); a service with no workload manifest, or Istio manifests apart from every workload, change nothing; data plane labels (ADR 0017) take precedence.
- 0025 Library versions (#51): `LibraryVersions` reads the versions a Maven module declares (own version, management, then Spring Cloud / Spring Boot line via `kb/versions/boms.yaml`); `DefaultsKb.forProject` is a module's view: a default checked on another major.minor stays `LIBRARY_DEFAULT`, its evidence and one note per service and library say so; no readable version, no claim.

## Related work (cite it, do not duplicate it)

- [retryamp](https://github.com/rashedhasan090/retryamp): the same graph math over a hand-written spec. A possible export target.
- [Mehan and Saluja, arXiv 2608.25403](https://arxiv.org/html/2608.25403): retry amplification factor; Python-only regex study.
- [RPCShield](https://github.com/uber-research/rpcshield) (Uber, SOSP '26): fail-open / fail-close static analysis for Go.
- [WASABI](https://www.microsoft.com/en-us/research/?p=1068147) (SOSP '24): LLM-assisted detection of retry bugs inside code.
- Mendonça, Aderaldo, Cámara, Garlan, ICSA 2020: PRISM model of Retry and Circuit Breaker; followed by ResilienceBench.

## Git

Conventional Commits (`feat(core): …`, `test(analysis): …`). One logical change per commit. Run `./mvnw verify` before committing.