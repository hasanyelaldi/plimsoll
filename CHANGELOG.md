# Changelog

All notable changes to Plimsoll are listed here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and versions follow [Semantic Versioning](https://semver.org/spec/v2.0.0.html). Before 1.0, a minor version may change
the report format and the rules.

## [Unreleased]

## [0.6.0] - 2027-01-02

How far a report can be trusted: a library default checked on another version than the project uses says so (ADR 0025),
Spring AI's OpenAI retries through the OpenAI Java SDK are modelled, PLM-C1 finds more mechanisms outside the model, and
`edges-hint.yaml` can name a circuit breaker the code scan cannot follow. The findings and figures on TrainTicket and
petclinic do not change.

### Collectors

- A library default checked on another major.minor version than the project uses says so (ADR 0025, #51): its evidence
  names the project's version and the POM line, and a note per service and library appears when such a default is in the
  service's edges. The value stays `LIBRARY_DEFAULT`; figures and severities do not change.
- The versions come from the Maven module's POM and its parent, and from the Spring Cloud release train or Spring Boot
  version through the new `kb/versions/boms.yaml`. Gradle builds and Istio have no readable version, so nothing is said.
- Spring AI's OpenAI starter from 2.0.0-M5 to 2.1.1 becomes an edge to `openai` with the retries of the OpenAI Java SDK
  (#108): 4 tries of 60 s by default, jittered back-off from 500 ms to 8 s, on I/O errors, 408, 409, 429 and 5xx.
  `max-retries` and `timeout` are read from `spring.ai.openai.chat` and `spring.ai.openai`. Settings that do not reach
  the client (`spring.ai.retry.*`, the deprecated `chat.options`, the timeout in 2.0.1) are notes. Such services had a
  PLM-C1 warning before.
- PLM-C1 also finds Spring Kafka redelivery (`DefaultErrorHandler`, `@RetryableTopic`), NGINX (`proxy_next_upstream`,
  its tries, `proxy_read_timeout`, an upstream with two or more servers), Kong (declarative configuration,
  `KongIngress`), Linkerd `ServiceProfile` and Envoy Gateway `BackendTrafficPolicy` (#42). A file outside every service
  module is the finding's location. No figure changes, but a project with such files gets new warnings.
- An `edges-hint.yaml` method entry may name the reactive Spring Cloud CircuitBreaker around it with `circuitBreaker:
  <id>` (#98), for a `run` the code scan cannot follow. Runs the scan does follow now also reach the edges of method
  entries. The layer tries once, so A1 does not change; its TimeLimiter is the per-try timeout, so such an edge can get
  A2b findings.

### Documentation

- ADR 0025 (library versions); ADR 0015 covers breakers on hinted edges.
- `findings/`: the TrainTicket and petclinic reports are regenerated. 39 Spring Cloud Gateway defaults on TrainTicket
  (2.2, checked on 5.0) and 25 Resilience4j defaults on petclinic (2.3, checked on 2.4) now name the project's version.

## [0.5.0] - 2026-12-22

Collector accuracy on real repositories: one request runs one request handler (ADR 0022), a host chosen in branches
gives one edge per branch (ADR 0023), requests made only at startup are notes, and Istio manifests of another
deployment variant no longer apply (ADR 0024). TrainTicket's 128 code edges are found (#55) and its A1 errors then go
from 21 to 12; on petclinic customers- and visits-service go from at least ×3 to ×2,
and vets-service from at least ×2 to ×1.

### Analysis

- An alternative may hold several edges (ADR 0022, #131, part 1). `Edge.alternatives` names the alternatives of the
  edge's `choice` it belongs to (spec: `alternatives: [a, b]`, only with `choice`); PLM-A1 takes, per choice, the most
  over its alternatives of the sum within each, and names the largest in its detail, e.g. `max over 3 alternatives of
  requests of tp (cheapest)`. An edge without `alternatives` is an alternative of its own, so ADR 0012 choices and
  every existing report are unchanged. PLM-C4 bounds tries per request the same way. No collector sets it yet.
- Code edges are alternatives of the request handlers that reach them (ADR 0022, #131, part 2). `ClientCallScanner`
  reads a module's `@RequestMapping` / `@GetMapping` / ... methods and follows calls in the module by method name and
  number of arguments (depth 8); each request lists the handlers that may reach it. `HttpClientCollector.discover`
  puts an edge every request of which a handler reaches in the choice `requests of <service>`, with those handlers as
  its alternatives; an edge some request of which no handler reaches stays outside it. On TrainTicket A1 goes from
  21 to 17 errors (route-plan at least ×27 → ×9, config ×3105 → ×513); petclinic's figures do not change.
- A Spring Cloud Gateway's routes and its own request handlers are alternatives of one choice (ADR 0022, #131, part
  3; #58). The gateway's choice is renamed from `routes of <gateway>` to `requests of <gateway>`; each route stays an
  alternative of its own, and the code edges of the gateway's handlers join the same choice. On petclinic
  customers-service and visits-service go from at least ×3 to ×2: `ApiGatewayController#getOwnerDetails` is no longer
  added to the routes. TrainTicket's figures do not change.

### Collectors

- Istio manifests of another deployment variant no longer apply to a caller deployed only without Istio (ADR 0024,
  #49). A directory of Kubernetes workload manifests is a deployment variant; it comes with Istio when an Istio
  manifest is in it or above it. When one variant does, a caller whose workloads are all in variants without Istio
  gets no Istio layer, with a note; a note per variant says what it deploys. Data plane labels (ADR 0017) still take
  precedence. A `.yaml.sample` / `.yml.sample` Kubernetes file counts as a workload manifest for variants only (how
  TrainTicket's `quickstart-k8s` deploys). On TrainTicket the gateway and `ts-food-delivery-service` lose the Istio
  default: the 34 A3 `INFO` on the gateway's routes go, A1 errors 17 → 12.
- A request that only startup callbacks reach is a note, not an edge (#54). `ClientCallScanner` lists, for each
  request, the startup callbacks from which it can be reached (by the same name-based call graph as request
  handlers): `@EventListener` / `ApplicationListener` on an `Application*Event`, `@PostConstruct`,
  `ApplicationRunner` / `CommandLineRunner#run`, `SmartInitializingSingleton#afterSingletonsInstantiated`, and
  `@Bean` methods returning an `ApplicationRunner` or `CommandLineRunner`. A request that such a callback reaches and
  no request handler does runs once per start, so it no longer counts in A1; the note names the callback with its
  `file:line`. A request that a handler also reaches stays an edge. On petclinic, genai-service→vets-service (an
  `@EventListener` on `ApplicationStartedEvent`) becomes a note and vets-service goes from at least ×2 to ×1.
- A URI chosen in branches gives one edge per host (ADR 0023, #137). A local variable assigned in its method, such as
  TrainTicket's `requestUrl = ""` set in an `if` and an `else`, has the values of its initializer (unless `""` or
  `null`) and of each assignment; when every value folds to a host, the request gives one request per value. The
  request handlers that reach it are split into one alternative per value (per combination, up to 16), so A1 counts
  one branch at services both branches reach; a request no handler reaches gives the choice `branches at
  <file:line>`. If one value does not fold, the request stays a note that names every assignment. On TrainTicket
  "host computed at run time" notes go from 12 to 1; the new edges raise e.g. ts-config-service from at least ×513 to
  ×756 (before #49).
- A `@LoadBalanced` RestTemplate's per-try timeout comes from how its `@Bean` builds it (#136), checked by the new
  `RestTemplateTimeoutOracleTest` against spring-web 7.0.9 and Spring Boot 4.1.1: `new RestTemplate()` has no connect
  or read timeout (`unlimited`, `kb/defaults/spring-web.yaml`); a `RestTemplateBuilder` given literal connect and read
  timeouts (`connectTimeout` / `setConnectTimeout`, `readTimeout` / `setReadTimeout` with `Duration.ofMillis` /
  `ofSeconds` / `ofMinutes`) gives up a try after both. Anything else (a bare builder, `requestFactory(...)`,
  customizers, a `RestTemplateCustomizer` bean) stays `UNKNOWN`, now with the reason. With LoadBalancer retries, a
  finite per-try timeout no longer stands for the layer's overall timeout. TrainTicket's figures do not change.
- `@LoadBalanced` RestTemplate and RestClient edges get Spring Cloud LoadBalancer's blocking retries (#130), checked
  by the new `BlockingLoadBalancerRetryOracleTest` against spring-cloud-commons 5.0.3 and spring-retry 2.0.13
  (`kb/defaults/spring-cloud-loadbalancer-blocking.yaml`). Unlike the WebClient filter, the blocking path retries only
  with spring-retry on the classpath, is on by default then, retries a GET only (any method with
  `retry-on-all-operations`), `(same + 1) x (next + 1)` tries, and never waits. Whether spring-retry is there is read
  from the module's build files; not declared is `UNKNOWN`, since another dependency may bring it.
- Their retry conditions (ADR 0014, #135): the blocking path retries every IOException, so a read timeout
  (`SocketTimeoutException`) is retried with connection failures and resets; once it gives up, the last error is
  passed on inside RestTemplate's `ResourceAccessException`; a service without instances fails before anything is
  sent, with no 503. Checked by `BlockingLoadBalancerRetryOracleTest`; the A3 tries and per-class A1 figures can use
  them.
- Client calls in code (#55): a URI built by a method of the same class whose body is a single `return`, such as
  TrainTicket's `getServiceUrl("ts-order-service")` returning `"http://" + serviceName`, is folded with the call's
  arguments, one level deep. The host's evidence names the helper's `return`. In TrainTicket, 128 RestTemplate
  requests become edges (145 "host computed at run time" notes down to 12); their http-client layer stays `UNKNOWN`
  (Ribbon, not Spring Cloud LoadBalancer), and A1 now passes the limit on 21 services (see #131 for an over-count).
- A directory with only `src/main/java` (no `edges-hint.yaml`, no Spring configuration file) is a service module only
  when its code starts a Spring Boot application (`@SpringBootApplication` or `SpringApplication.run`, #50). Shared
  libraries and tools are listed in Notes instead of becoming services: in TrainTicket, `ts-common` and two modules
  under `old-docs` (41 service modules instead of 44).

### Fixed

- The alternatives of an edge (ADR 0022) are kept sorted, so reports no longer list them in a different order from
  one run to the next.

### Documentation

- ADR 0022 Request handlers as alternatives (#131, #58), amending ADR 0012; ADR 0023 Hosts chosen in branches (#137);
  ADR 0024 Deployment variants (#49).
- `findings/trainticket.md` and `findings/petclinic.md`: reports regenerated on the v0.5 collectors, with hand checks
  of the code edges (#55), request handlers (#131), branches (#137), deployment variants (#49) and startup requests
  (#54). TrainTicket: 12 error, 159 warn, 565 info; petclinic: 4 error, 4 warn, 16 info.

## [0.4.0] - 2026-12-12

Traces count what an outage does: tries that never reached the callee are now counted (ADR 0021), and database and
broker client spans are no longer mistaken for calls between services.

### CLI and report

- `--traces` (#120): a client span to a database or a broker (`db.system`, `db.system.name`, `messaging.system`) is
  not a call between services, so it no longer shows up in Notes as a client span that reached no service. Coverage
  counts such spans per kind under Traces read, e.g. `not calls: database (58 spans)`.
- `--traces` (ADR 0021, #119): a try that did not reach the callee is counted. A client span with no server span
  under it and no service in its `server.address` is a call to B when its endpoint (`server.address:server.port`, or
  the scheme's default port) was served by server spans of B, and of no other service, in the files read. It counts in
  the tries per request and in the observed amplification, and a note per caller and endpoint names the client and the
  server span that linked it. An endpoint several services served stays a note. In petclinic, the gateway's retries
  to a stopped customers-service now show as "observed up to 2 tries per request".

### Documentation

- ADR 0021 Tries that did not reach the callee (#119), amending ADR 0020.
- `findings/petclinic.md`: the petclinic trace report shows the outage tries (up to 2 per request on
  api-gateway→customers-service) and counts JDBC spans as `not calls: database (58 spans)`; both gaps are fixed.

## [0.3.0] - 2026-12-07

Traces and running configuration next to the declared graph: OpenTelemetry traces show what was observed (PLM-C3,
PLM-C4), dumps of a running environment show where it differs from what is declared (PLM-C2). Also failure classes,
circuit breakers, Istio ambient mode and mesh HTTPRoutes, and Spring AI's retries to an external LLM provider.

### Analysis

- PLM-C3 Observed call not in the graph (ADR 0020, #114): a call between two services that traces show and the
  graph has no edge for: `WARN`, one finding per pair, with the number of calls and the first three spans. Values
  counted in traces carry the new source `OBSERVED` (`<file>:<line> (trace …, span …)`); they are a sample, never a
  bound, and never go into the graph, so every other rule computes what it did.
- PLM-C4 Observed more than the graph allows (ADR 0020, #114): `WARN` when traces show more tries on an edge in one
  request of the caller than the graph's attempt counts and fanout allow, or more calls at a service in one request
  than PLM-A1's bound, when the graph's values are known. PLM-A1 keeps its figure and severity and adds "observed up
  to ×n", and for an edge into the service with an unknown fanout, the tries per request traces show on it.
- PLM-A2a with an unknown per-try timeout (#112): the backoff alone is a lower bound of the budget; when it
  already exceeds the caller's deadline, `WARN` "budget at least … (backoff alone) > deadline …, at most k of n tries
  fit", tagged `depends-on-unknown`. Otherwise the finding stays `INFO`.
- PLM-C2 Declared configuration differs from what runs (ADR 0016, #25): `WARN`, one finding per service and
  setting, with the declared value and the one that runs, each with its source.
- Failure classes (ADR 0014, #24): a layer records which failures it retries and what it passes on once it gives up.
  Istio's `retryOn` conditions and its 503/504 answers are mapped from the Envoy source of Istio 1.31's proxy;
  Spring Cloud Gateway's `Retry` conditions and its answers (500 after a connection failure or reset, 503 for a
  service without instances, 504 after a response timeout) from oracle tests on the real gateway; Spring Cloud
  LoadBalancer's retryable exceptions and status codes, and Resilience4j's default of retrying every exception, from
  oracle tests too.
- PLM-A3 reads them (#24): a non-idempotent edge is `ERROR` when a failure the callee may have processed is retried,
  with the most tries over those classes and, when every layer's conditions are known, a class that causes it
  (e.g. "2 tries (on reset)"). An edge retried only when the request was not sent is `INFO`, "retried only when the
  request was not sent, n tries". The finding lists the known conditions with their sources. Unknown conditions
  retry every class, so the finding is as before. On TrainTicket the 34 POST routes under the Istio default are now
  `INFO`.
- PLM-A1 adds the figure per failure class at a service (#24), e.g. "by failure class at c: ×15 for not-sent, ×5
  for any other class", when every layer on the edges into it has known conditions and some class is below the
  bound. Above those edges the class is unknown, so they keep their bound; the severity stays on the bound. On
  petclinic, customers-service and visits-service show ×2 for a 4xx status.

### Collectors

- Gateway API `HTTPRoute` (ADR 0018, #27): a route whose parent is a Service becomes an Istio layer, converted as
  Istio 1.31 does: `retry.attempts` n is n + 1 tries, `retry.codes` add to the connection failures, no `retry` is the
  mesh default, `timeouts.request` / `backendRequest` are the route and per-try timeouts. A `retry` without
  `attempts` is `UNKNOWN`: its default depends on the installed Gateway API version. Read only when Istio manifests
  or data plane labels are there; otherwise a note.
- Istio data plane mode (ADR 0017, #27): with Istio data plane labels in the Kubernetes manifests
  (`istio-injection`, `istio.io/rev`, `sidecar.istio.io/inject`, `istio.io/dataplane-mode`, `istio.io/use-waypoint`),
  each service's mode is read from its namespace and workload. An edge gets no Istio layer when its caller has
  neither a sidecar nor ambient mode, or is in ambient mode and its callee has no waypoint (ztunnel applies no HTTP
  policy); a note names the labels. A caller of unknown mode keeps the layer, with a note. Without any such label
  nothing changes.
- Istio MeshConfig (ADR 0016, #25): the `defaultHttpRetryPolicy` of the `istio` ConfigMap (or `istio-<revision>`),
  an `IstioOperator` or Helm `meshConfig` values replaces Istio's default policy for routes without `retries` and
  hosts without a VirtualService, as `route.go` of Istio 1.31 does. Such a file alone puts the graph in the mesh.
  Definitions that differ leave the mesh policy `UNKNOWN`, with a note.
- Istio: a `retries` block without `attempts` is now one try (proto3 reads it as 0, which turns retries off in
  `retry.go`), not `UNKNOWN`. Testbed reports are unchanged.
- Spring AI (#19, ADR 0019): a service with the OpenAI model starter in its `pom.xml`, at a version whose chat model
  retries with Spring AI's `RetryTemplate` (2.0.0-M1 to M4), gets an edge to the external service `openai` with a
  `spring-ai` layer from `spring.ai.retry.*`: `max-attempts` counts retries only (default 10, so 11 tries), backoff
  2 s × 5 up to 3 min without jitter, retried on `ResourceAccessException` and 5xx (plus `on-http-codes`, 4xx with
  `on-client-errors`, minus `exclude-on-http-codes`). Its PLM-C1 detection goes. Other starters and later versions
  (OpenAI Java SDK, #108) are notes. On petclinic, openai is at least ×22 (PLM-A1 `ERROR`).
- Istio (#105): with one try (`attempts: 0` or no `attempts`), a VirtualService route's or the mesh policy's
  `perTryTimeout` is no longer used, since `retry.go` drops the retry policy and its per-try timeout; the route
  timeout bounds the try, and a note names the `perTryTimeout` that is not applied.
- `/actuator/configprops` dumps (ADR 0016, #25): `plimsoll analyze <dir> --effective <service>=<file>` reads the
  JSON of a running service's configprops endpoint. Its Resilience4j, Spring Cloud Gateway, LoadBalancer and
  CircuitBreaker beans replace the declared properties under their prefixes, so the graph is the one that runs;
  each value's evidence is `<dump>:<line> (<JSON pointer>; origin: ...)`. Each value of an edge from that service
  that differs from the declared graph (tries, timeouts, backoff, retry conditions, breaker, or an edge that only one
  side has) is a PLM-C2 finding; `spring.ai.*` values set at run time are compared key by key. Masked values (the
  Spring Boot default) are noted and keep their declared value. `ConfigPropsOracleTest` checks against Spring Boot
  4.1 with Actuator that the values read are the ones the libraries use. The Coverage section lists the dump.
- Envoy route dumps (ADR 0016, #25): `--effective <service>=<file>` also reads a sidecar's Envoy `config_dump` (the
  admin endpoint's JSON, whole or with `?resource=dynamic_route_configs`), and a service may have one dump of each
  format. Each route to an outbound service becomes the `istio` layer of the edges from that service to it, with
  Envoy's semantics: `num_retries` + 1 (default 1 retry), no `retry_policy` on the route or its virtual host is one
  try, `timeout: 0s` is none and an absent one 15 s, `per_try_timeout` defaults to the route timeout and the
  back-off to 25 ms (`kb/defaults/envoy.yaml`, from the Envoy that Istio 1.31's proxy pins), and
  `retriable_status_codes` are conditions of their own (ADR 0014). The test fixture is Istio's own config_dump test
  data, unchanged.
- Resilience4j: `@CircuitBreaker` becomes the layer's breaker (ADR 0015, #22), with its settings from
  `resilience4j.circuitbreaker.instances` and `configs` and its position from the aspect orders (by default Retry
  wraps the breaker, so it counts each try). Defaults are in `kb/defaults/resilience4j-circuitbreaker.yaml`; how
  Spring Boot resolves an instance (its `baseConfig`, a config of its own name, `configs.default`) is checked by
  `CircuitBreakerConfigOracleTest`. A wait in the open state with exponential backoff or randomized wait is
  `UNKNOWN`, and one below 1 ms is invalid input, as Resilience4j refuses to start. The "not modelled yet" note is gone.
- Spring Cloud Gateway: a route's first `CircuitBreaker` filter becomes the breaker of its outermost gateway layer
  (ADR 0015, #22). Its position comes from the filter order (listed before `Retry`: it wraps all tries; after: it
  counts each try; no `Retry`: `UNKNOWN`), as the gateway oracle checks. Its name is the `name` argument, or the first
  argument of the shortcut form `CircuitBreaker=cb` (oracle). Its settings come from Spring Cloud CircuitBreaker
  (#18, below). A further breaker on the same route is a note. On petclinic every route lists
  `defaultCircuitBreaker`; the findings are unchanged.
- Spring Cloud CircuitBreaker (#18): the gateway's `Customizer<ReactiveResilience4JCircuitBreakerFactory>` beans are
  read (`configureDefault`, `configure(..., ids)`, `CircuitBreakerConfig` and `TimeLimiterConfig` as `ofDefaults()` or
  `custom()...build()` with literal values), together with Resilience4j instances and configs named like the id and
  `spring.cloud.circuitbreaker.resilience4j.disable-time-limiter(-map)`. They give gateway breakers their settings.
  Each `CircuitBreaker` filter's TimeLimiter caps the overall timeout of a `Retry` listed after it and the per-try
  timeout otherwise. What cannot be followed is `UNKNOWN` and named. The resolution order is checked against the
  real factory by `SpringCloudCircuitBreakerOracleTest`. On petclinic the breakers get `CircuitBreakerConfig.ofDefaults()`
  and the 10 s TimeLimiter; the findings are unchanged.
- Spring Cloud CircuitBreaker call sites (#18): `create("id")` on a reactive factory and its `run(...)`, inline or
  through a local, followed through `transform(it -> ...)` and locals to the requests it wraps: those written inside
  it, and those of a `receiver.method(...)` it calls (one level, as the client call scanner names methods). Each such
  request's edge gets a `resilience4j` layer outside the HTTP client: one try, the breaker, and its TimeLimiter as
  per-try and overall timeout; it passes errors on as they are (`givesUpAs`, oracle). A `run` fallback is noted. The
  blocking factories and `create(id, group)` are noted, not modelled, and stay in PLM-C1; the reactive factories
  left PLM-C1. On petclinic, `getOwnerDetails` wraps api-gateway→visits-service (GET /pets/visits) and the C1 warning
  on api-gateway is gone (3 error, 4 warn, 16 info).

### Spec format

- `retryOn` lists failure classes (`not-sent`, `reset`, `timeout`, `status-503`, or a status code such as `503`);
  any other name is invalid input (#24).
- A layer may have a `circuitBreaker` (name, position relative to the layer's retry, failure rate threshold,
  sliding window, minimum calls, wait in the open state); an absent field is `UNKNOWN` (ADR 0015, #22).
- A layer may be `kind: spring-ai`, whose `maxAttempts` counts retries only, as Spring AI's does (#19).
- A service may say `external: true` (ADR 0019, #19): a callee outside the system, never an entry, with no outgoing
  edges. PLM-A1 counts it against the same limit and says `external callee`; PLM-A2b gives no finding for one
  without a `deadline`.

### CLI and report

- `--traces <file>` (ADR 0020, #114): OTLP JSON traces, one object or newline-delimited batches as the Collector's
  `file` exporter writes them; repeatable, for a spec or a directory, no network. A call is a client span with a
  server span of another service of the graph under it; spans of other names, such as Envoy sidecars, are passed
  through, and without a server span the first label of `server.address` names the callee. Coverage lists each file
  under Traces read with its `service.name`s that match no service; client spans that reach no service and graph
  edges no trace shows are notes. Invalid OTLP JSON is exit code 2.
- Text and Markdown reports list the circuit breakers after the findings, each value with its source (#22). No rule
  reads them yet, and SARIF output is unchanged.
- SARIF: `tool.driver` carries the Plimsoll version (`version`, `semanticVersion`), so code scanning can tell when
  results changed with the tool (#85).

### Documentation

- README documents `--traces` (#114): how to export traces with the OpenTelemetry Collector's `file` exporter, how
  calls and requests are read from spans, PLM-C3 and PLM-C4 in the rule table, `OBSERVED` in the provenance table,
  and what traces cannot show. The usage block shows the current help, including `--effective`.
- README links the [plimsoll-demo](https://github.com/hasanyelaldi/plimsoll-demo) repository and explains the
  fingerprint warning `upload-sarif` logs; ADR 0013 records it (#85).
- `findings/petclinic.md` compares petclinic with traces of a real run (#114): no PLM-C3 or PLM-C4; tries that never
  reach the callee (#119) and database client spans (#120) are open gaps.

### Build

- CI also runs the GitHub Action with the last release, downloaded from Maven Central, so its SHA-256 and signature
  checks run on Linux and macOS (#83).

## [0.2.0] - 2026-11-12

Plimsoll in CI: SARIF output for code scanning and a GitHub Action that runs the analysis and uploads it.

### CLI and report

- `--format=SARIF`: SARIF 2.1.0 for code scanning; a finding is placed at the first `file:line` among its values
  (ADR 0013, #75). Each result has its own `primaryLocationLineHash`, so findings that share a line stay separate
  alerts (#76).
- GitHub Action (`uses: hasanyelaldi/plimsoll@v0.2.0`): downloads the release jar, checks its SHA-256 and signature,
  runs the analysis and uploads SARIF to code scanning; fails on findings at or above `fail-on` after the upload (#76).

### Build

- CI runs the GitHub Action on Linux and macOS (#76).
- `plimsoll --version` prints the project version from the POM instead of a hard-coded string (#73).

## [0.1.0] - 2026-11-08

First release: static analysis of retry, timeout and amplification settings across a service graph, from a
hand-written spec or from the configuration of a directory of services.

### Analysis

- Rules PLM-A1 (amplification, with `UNBOUNDED` for cycles), PLM-A2a (retry budget exceeds the caller's deadline),
  PLM-A2b (abandoned work), PLM-A3 (retry on a non-idempotent edge), PLM-A4 (zero backoff, no jitter) and PLM-A5
  (layered retries on one edge or one path) (#2, #3).
- Several layers on one edge, outermost first; attempts multiply across layers (#7).
- Alternative edges of one routing decision (`choice`): A1 takes the largest within a choice and adds up across choices
  (ADR 0012, #48).
- An absent timeout is the known value `unlimited`, not `UNKNOWN` (ADR 0011, #38).
- PLM-C1: retry, timeout and breaker mechanisms no collector models (Spring Retry, Failsafe, Feign, Hystrix, gRPC,
  OkHttp, Apache HttpClient 5, Reactor retry, MicroProfile Fault Tolerance, Spring AI and others) are reported with
  `file:line`, from the patterns in `kb/detectors/mechanisms.yaml` (#23).
- Every value carries its provenance (`EXPLICIT`, `LIBRARY_DEFAULT`, `INFERRED`, `UNKNOWN`) and every finding lists the
  values it used; a finding that used an unknown value is tagged `depends-on-unknown` (ADR 0003).

### Collectors

- Resilience4j: Retry and TimeLimiter from `application.yml` and annotations, with `edges-hint.yaml` naming the callee
  of each client method (#5).
- Istio: `VirtualService` retries and timeouts, `DestinationRule`, and Istio's implicit default retry policy (#6).
- Spring Cloud Gateway: routes to `lb://` services become edges with their `Retry` filters, response timeouts and
  route metadata; the routes of a gateway are one choice; `${NAME:default}` placeholders in route URIs resolve to
  their default (#17, #38, #46, #48).
- HTTP clients: Spring Cloud LoadBalancer retries and client timeouts (#8, #38); WebClient, RestClient and RestTemplate
  requests to a known service through a `@LoadBalanced` client become edges (#37).
- Edge idempotency from the HTTP method, per RFC 9110, as a `LIBRARY_DEFAULT` (ADR 0008, #20).
- Deadline, entry and fanout in collected graphs, from `edges-hint.yaml` (ADR 0009, #21).
- Several repositories analysed by checking them out side by side under one directory (ADR 0010, #13).

### Library semantics

Oracle tests run the real libraries in test scope and pin the behaviour Plimsoll encodes:

- Resilience4j: attempt counting, decorator order, configuration binding, TimeLimiter order (#4, #5).
- Spring Cloud Gateway: Retry attempt counting and defaults, filter order (a CircuitBreaker before Retry wraps all
  tries), a TimeLimiter timeout is never retried, response timeouts, first matching route only (#31, #38, #48).
- Spring Cloud CircuitBreaker: how the Resilience4j factory picks an id's breaker and TimeLimiter; a breaker runs the
  call once and passes its error on (#18).
- Spring Cloud LoadBalancer: retry counting; exceptions retried for every method, status codes for GET only (#8).
- Spring: duration parsing, annotation order, HTTP client timeouts.

Library defaults are in `kb/defaults/`, one file per library, each entry with its source and how it was verified.

### CLI and report

- `plimsoll analyze <spec-or-dir>` with `--max-amp`, `--fail-on` and `--format` (`TEXT`, `MARKDOWN`); exit codes 0, 1,
  2 (#2, #35).
- A Coverage section (files read per service, layer kinds searched and found per edge, configuration not read) and a
  Notes section for collected directories (#23).
- Deterministic output: the same input gives a byte-identical report.
- One executable jar, `plimsoll.jar`.

### Documentation

- README with usage, rules, provenance and known limitations (#60).
- ADRs 0001–0012 in `docs/adr/` (#62).
- Testbed runs with a hand check of every finding: spring-petclinic-microservices (`findings/petclinic.md`, #9) and
  TrainTicket (`findings/trainticket.md`, #28).

### Build

- Java 21, Maven multi-module build, CI on every push and pull request (#1).
- `release` profile for Maven Central through the Central Portal (#64).

[Unreleased]: https://github.com/hasanyelaldi/plimsoll/compare/v0.6.0...HEAD
[0.6.0]: https://github.com/hasanyelaldi/plimsoll/releases/tag/v0.6.0
[0.5.0]: https://github.com/hasanyelaldi/plimsoll/releases/tag/v0.5.0
[0.4.0]: https://github.com/hasanyelaldi/plimsoll/releases/tag/v0.4.0
[0.3.0]: https://github.com/hasanyelaldi/plimsoll/releases/tag/v0.3.0
[0.2.0]: https://github.com/hasanyelaldi/plimsoll/releases/tag/v0.2.0
[0.1.0]: https://github.com/hasanyelaldi/plimsoll/releases/tag/v0.1.0
