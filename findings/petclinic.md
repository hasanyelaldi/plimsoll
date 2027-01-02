# First real run: spring-petclinic-microservices

Issue #9. Testbed choice: ADR 0005. The full generated report is in [`petclinic-report.md`](petclinic-report.md).

## Setup

| Input | Value |
| --- | --- |
| spring-petclinic-microservices | `1d76b00d683e86b62867a6bf59530f8ab301244f` (7 Oct 2026), Spring Boot 4.0.1, Spring Cloud 2025.1.0 (Gateway 5.0.0) |
| spring-petclinic-microservices-config | `323993ce2519c6d02df63e08bf4458d123d3b611` (2 May 2026), read by hand only (and served by the config server in the trace capture) |
| Traces | OpenTelemetry Java agent 2.34.0, Plimsoll main after #118; see [Traces (#114)](#traces-114) |
| Plimsoll | `3851edd` (main after #35); report regenerated after #23 (PLM-C1, Coverage section) after #37 (client calls in code), #38 (unlimited timeouts, ADR 0011), #48 (alternative routes, ADR 0012), #24 (A3 reads retry conditions, A1 per-class figures, ADR 0014) #22 (circuit breakers listed, ADR 0015), #18 (Spring Cloud CircuitBreaker `Customizer` read, then `cbFactory.create` call sites), #19 (Spring AI retry to the external provider `openai`, ADR 0019) and #54 (startup-only requests are notes; reports regenerated on main after #148) and #51 (library versions, ADR 0025; both reports regenerated on `a40d679`, main after #157), same command |

```bash
git clone https://github.com/spring-petclinic/spring-petclinic-microservices.git
git -C spring-petclinic-microservices checkout 1d76b00d683e86b62867a6bf59530f8ab301244f
./mvnw -q -DskipTests package
java -jar plimsoll-cli/target/plimsoll.jar analyze --format=MARKDOWN spring-petclinic-microservices
```

No file in petclinic was changed and no `edges-hint.yaml` was added: this is what Plimsoll finds on the repository as it is. Exit code 1. Two runs gave byte-identical output.

## Result

After #54: **4 error, 4 warn, 16 info**: genai-service→vets-service runs only at startup and is a note, not an edge, so vets-service is ×1 and its A1 and A2b INFO are gone. After #19: 4 error, 4 warn, 18 info: genai-service's OpenAI starter becomes an edge to the external service `openai` with a `spring-ai` layer, which gives the new A1 ERROR (×22), an A5 WARN on api-gateway→genai-service→openai, and A2a and A4 INFO on the new edge; the C1 on genai-service is gone, because the Spring AI retry it flagged is now modelled. See [Spring AI and the LLM provider (#19)](#spring-ai-and-the-llm-provider-19). After #18: 3 error, 4 warn, 16 info: the C1 on api-gateway is gone, because the reactive Spring Cloud CircuitBreaker it flagged is now modelled. After #37: 3 error, 5 warn, 16 info. The graph has one entry (`api-gateway`) and seven edges: four from Gateway routes and three from `@LoadBalanced` WebClient calls found in code. The first run (before #37) gave 3 error, 5 warn, 10 info on the four route edges only; the six new findings are all INFO.

| Service | Amplification |
| --- | --- |
| api-gateway | ×1 |
| customers-service | at least ×2 |
| genai-service | ×2 |
| vets-service | ×1 |
| visits-service | at least ×2 |
| openai (external) | at least ×22 |

"At least": the edges found in code have no fanout (ADR 0009: fanout comes only from a hint), so A1 counts them as 1 and reports INFO with `depends-on-unknown` instead of a plain number.

| Severity | Rule | Location | Detail |
| --- | --- | --- | --- |
| ERROR | A1 | openai | at least ×22 (genai-service ×2), limit 10; external callee; by failure class ×2 for a 4xx status, ×22 for any other class |
| ERROR | A3 | api-gateway→customers-service | non-idempotent call retried, 2 tries (on reset) |
| ERROR | A3 | api-gateway→genai-service | non-idempotent call retried, 2 tries (on reset) |
| ERROR | A3 | api-gateway→visits-service | non-idempotent call retried, 2 tries (on reset) |
| WARN | A4 | api-gateway→customers-service, genai-service, visits-service | zero backoff |
| WARN | A5 | api-gateway→genai-service→openai | retries on 2 edges of one path |
| INFO | A1 | customers-service, visits-service | at least ×2 (fanout of a code edge `UNKNOWN`); max over 2 alternatives of requests of api-gateway; by failure class ×1 for a 4xx status, ×2 for any other class |
| INFO | A2a | the three retried route edges | cannot evaluate (gateway deadline `UNKNOWN`) |
| INFO | A2a | genai-service→openai | cannot evaluate (genai-service deadline and the provider call's per-try timeout `UNKNOWN`) |
| INFO | A2b | the seven edges between services | cannot evaluate (callee deadline `UNKNOWN`); none on genai-service→openai, an external callee without a deadline (ADR 0019) |
| INFO | A4 | the three retried route edges, genai-service→openai | no jitter |

### Edges found in code (#37)

| Edge | Operation | Call site | How the host was found |
| --- | --- | --- | --- |
| api-gateway→customers-service | `GET /owners/{ownerId}` | `CustomersServiceClient.java:36` | string literal `http://customers-service/owners/{ownerId}` |
| api-gateway→visits-service | `GET /pets/visits` | `VisitsServiceClient.java:44` | field `hostname` initialised to `http://visits-service/`; the evidence names its reassignment in `setHostname` (line 55), which only tests call |
| genai-service→vets-service | `GET /vets` | `VectorStoreController.java:68` | local variable `vetsHostname` |

All three clients are the `@LoadBalanced WebClient.Builder` beans of their module (`ApiGatewayApplication.java:60`, `AIBeanConfiguration.java:26`), traced from the constructor parameter. LoadBalancer retries are off (`spring.cloud.loadbalancer.retry.enabled` not set), so each adds an `http-client` layer with 1 try. The three `AIDataProvider` calls to customers-service (`GET /owners`, `POST /owners`, `POST /owners/{id}/pets`) take their host from `DiscoveryClient.getInstances("customers-service")` at run time and use a plain `RestClient`: they are listed as notes with `file:line`, not edges.

## Values used and their provenance

All four edges come from one `Retry` default filter (`spring-petclinic-api-gateway/src/main/resources/application.yml:15`) applied to every route.

| Value | Result | Source | Evidence |
| --- | --- | --- | --- |
| `totalAttempts` (customers, genai, visits) | 2 | `EXPLICIT` | `retries: 1` at `application.yml:17`, normalised as retries + 1 |
| `totalAttempts` (vets) | 1 | `EXPLICIT` | `methods: POST` at `application.yml:19`; vets-service serves only `GET /vets` (`VetResource.java:44`) |
| `idempotent` (customers) | false | `LIBRARY_DEFAULT` | `POST /owners`, `OwnerResource.java:57`; RFC 9110 §9.2.2 (ADR 0008) |
| `idempotent` (genai) | false | `LIBRARY_DEFAULT` | `POST /chatclient`, `PetclinicChatClient.java:57` |
| `idempotent` (visits) | false | `LIBRARY_DEFAULT` | `POST /owners/*/pets/{petId}/visits`, `VisitResource.java:56` |
| `backoff`, `multiplier`, `maxBackoff` | 0 ms, 1.0, 0 ms | `LIBRARY_DEFAULT` | Gateway 5.0.0 Retry docs: backoff disabled |
| `jitter` | false | `LIBRARY_DEFAULT` | Gateway 5.0.0 Retry docs |
| `entry` (api-gateway) | true | ADR 0009 | a Gateway with routes is an entry |
| `fanout` (gateway routes) | 1 | ADR 0009 | a gateway route has fanout 1 |
| `perTryTimeout` (gateway routes) | unlimited | `LIBRARY_DEFAULT` | `httpclient.response-timeout` and route `metadata.response-timeout` not set; gateway 5.0.x has no default (`GatewayTimeoutOracleTest`, ADR 0011) |
| `perTryTimeout` (code edges) | unlimited | `LIBRARY_DEFAULT` | `WebClient.builder()` with Reactor Netty sets no response timeout (`HttpClientTimeoutOracleTest`) |
| Retry `timeout` (overall) | unlimited | `LIBRARY_DEFAULT` | Retry `timeout` not set; gateway Retry docs |
| Spring AI version (genai) | 2.0.0-M1 | `EXPLICIT` | `spring-ai-bom` import at `spring-petclinic-genai-service/pom.xml:142`, `spring-ai.version` at `:20` |
| `totalAttempts` (genai→openai) | 11 | `LIBRARY_DEFAULT` | `spring.ai.retry.max-attempts` not set: 10 retries + 1 (`SpringAiRetryOracleTest`, on 2.0.0-M1 and 2.0.3) |
| `backoff`, `multiplier`, `maxBackoff` (genai→openai) | 2 s, 5.0, 180 s | `LIBRARY_DEFAULT` | `spring.ai.retry.backoff.*` not set (oracle) |
| `jitter`, overall timeout (genai→openai) | false, unlimited | `LIBRARY_DEFAULT` | the Spring AI `RetryPolicy` sets neither (oracle) |
| retried classes (genai→openai) | not-sent, reset, timeout, 5xx | `LIBRARY_DEFAULT` | `TransientAiException` and `ResourceAccessException`; a 4xx is not retried (oracle) |

### What stayed `UNKNOWN`

| Value | Why |
| --- | --- |
| `deadline` of every service | no `edges-hint.yaml` anywhere; ADR 0009 takes deadlines only from hints |
| `fanout` (genai→openai) | one model call per request plus one per tool round; the number of rounds depends on the model's answers |
| `idempotent` (genai→openai) | a chat completion is a `POST`, but whether repeating it is harmful is the system's choice: set it with an `operations` hint |
| `perTryTimeout` (genai→openai) | the read timeout of the `RestClient` that `OpenAiApi` uses is not collected |

Since #38 the per-try timeouts are known (unlimited), so the deadlines are the only missing A2 inputs and A2a and A2b name only them. Since #18 the 10 s TimeLimiter of `ApiGatewayApplication.java:88` is in the graph: `defaultCircuitBreaker`, listed before `Retry`, caps the overall timeout of every route's gateway layer, which no rule reads; `genaiCircuitBreaker`, listed after it, caps each try on the genai-service route, so its per-try timeout is 10 s. What-if, not part of the report above: with just `deadline: 10s` in an `edges-hint.yaml` for api-gateway, A2a reports `WARN budget unlimited > deadline 10 s, 0 of 2 tries fit (no per-try timeout)` on the three retried routes (3 error, 8 warn, 13 info). That is the real behaviour: a try that hangs is never cut short by the gateway's HTTP client, so the `Retry` filter cannot run; only the 10 s TimeLimiter of `defaultCircuitBreaker` ends it, and that timeout is not retried (#31).

## Hand check

Each finding was checked against the petclinic sources at the pinned commit and against the config repository.

| Finding | Verdict | Notes |
| --- | --- | --- |
| A1 ×2 on customers, genai, visits; ×1 on vets | correct for the collected graph | Upper bound over the worst operation of the route: POST is retried once, GET is not. The real graph has more edges (see gaps), so these are lower than the true bound. |
| A1 per class on customers, visits | correct | Since #24. The gateway route tries twice on what its `Retry` filter retries (connection failure, reset, timeout, 5xx) and once on a 4xx status; the WebClient edge from the gateway's controller tries once. So ×3 for most classes and ×2 for a 4xx. vets-service shows none: both edges into it (the gateway route and genai's WebClient) try once, so every class gives the bound ×2. |
| A3 on customers, genai, visits | true positive, with a nuance | The filter retries POST on `503` and on the default exceptions `IOException` and `TimeoutException`. A `503` usually means the request was not processed, but a POST that fails with an `IOException` after it was sent can be applied twice (duplicate owner, pet, visit). For genai, a retried `POST /chatclient` also repeats a paid LLM call. Since #24 A3 names a class that makes the retry unsafe: `reset`, from `IOException` (gateway oracle); the finding lists every retried class with its source. |
| A1 at least ×22 on openai (#19) | true positive, as a bound | Two gateway tries on `POST /api/genai/chatclient` × 11 Spring AI tries on each model call. The ERROR holds without the gateway: 11 tries on one edge are already above the limit of 10. The ×22 itself needs a gateway retry, which is rare here; see hypothesis 1 below. |
| A5 on api-gateway→genai-service→openai | true positive | The gateway `Retry` and the Spring AI `RetryTemplate` both retry on one path. |
| A2a / A4 INFO on genai-service→openai | correct | No deadline for genai-service; no jitter in Spring AI's policy. |
| A3 absent on vets | correct | vets-service has no POST; the Retry filter does not apply to its GETs. |
| A4 zero backoff, no jitter | true positive | No `backoff` arguments on the filter; the config repository does not override them. |
| A2a / A2b INFO | correct to stay silent | No deadline is configured anywhere; the response timeouts are known to be absent (#38). |
| C1 on genai-service (until #19) | true positive | A Spring AI model starter in `spring-petclinic-genai-service/pom.xml:27`. Since #19 the OpenAI starter is modelled, so the C1 is gone. The C1 on api-gateway (`ReactiveResilience4JCircuitBreakerFactory` in `ApiGatewayApplication.java:85`, `ApiGatewayController.java:44`) was a true positive until #18 modelled it. |
| `getOwnerDetails` breaker (since #18) | correct | `ApiGatewayController.java:60` runs `cbFactory.create("getOwnerDetails")` on `visitsServiceClient.getVisitsForPets(...)` through `transform`; the request in `VisitsServiceClient.java:44` is the edge api-gateway→visits-service (GET /pets/visits), which now has a `resilience4j` layer outside the WebClient: one try (oracle), the 10 s TimeLimiter as per-try and overall timeout, the breaker with `configureDefault`'s `ofDefaults()` settings. Its fallback (`emptyVisitsForPets()`) answers a failure instead of passing it on, which a note says; A1 still counts the failure as passed on (fail-close). The A1 figures at visits-service do not change: the layer tries once and passes classes on as they are. |
| Circuit breakers (listed since #22, settings since #18) | correct, one missing | Each route's breaker is `defaultCircuitBreaker` from `default-filters[0]`, listed before the default `Retry`, so it wraps all tries (filter order, gateway oracle #31). Its settings come from `configureDefault` in the `Customizer` at `ApiGatewayApplication.java:85-89`: `CircuitBreakerConfig.ofDefaults()` (50 %, count-based window of 100 calls, 100 minimum calls, 60 s open; `LIBRARY_DEFAULT` with `ApiGatewayApplication.java:87`) and a 10 s TimeLimiter (`EXPLICIT`, `:88`), as `SpringCloudCircuitBreakerOracleTest` resolves them. genai-service's route also has `genaiCircuitBreaker` (`filters[1]`, after `Retry`); a layer carries one breaker, so it is a note, but its TimeLimiter is applied. |
| Resilience4j version (since #51) | correct | Spring Cloud 2025.1.0 (`pom.xml:52`, version at `:32`) brings Resilience4j 2.3, while the breaker defaults were checked on 2.4.0. All 25 breaker values say so, and one note for api-gateway. The Gateway, LoadBalancer, Spring Web and Spring AI defaults were checked on the versions petclinic uses, so they carry no mark. Findings and figures are unchanged. |
| Sources not read: config server, profile documents, `profiles.active`, `creds.yaml` | harmless | The skipped `docker` documents only import the config server; the config repository has no retry, timeout or breaker settings. |

No false positives were found.

## Gaps (false negatives)

| Gap | Where in petclinic | Follow-up |
| --- | --- | --- |
| Calls whose host is computed at run time are notes, not edges | genai → customers (`AIDataProvider`, `DiscoveryClient`, incl. two POSTs) | — (by design in #37) |
| A fallback makes a failure fail-open | `getOwnerDetails` answers empty visits; A1 counts fail-close by design | — |
| A second breaker on one route | genai-service route: `genaiCircuitBreaker` inside `defaultCircuitBreaker`; the model holds one breaker per layer (ADR 0015), so the second one is a note | — |
| Tool calls behind the model edge | `PetclinicTools` (`@Tool` methods, incl. `addOwnerToPetclinic` and `addPetToOwner`, two POSTs to customers-service) runs between model calls; a retry above `POST /chatclient` reruns them (hypothesis 3) | #110 (`later`) |
| `stream()` and OpenAI from Spring AI 2.0.0-M5 on | petclinic uses `call()` on 2.0.0-M1, so neither applies; a streaming call does not retry, and the OpenAI Java SDK used from M5 on is modelled since #108 | #108 |

The Coverage section of the report lists the files read for each of the 8 modules (the external `openai` has none), the layer kinds searched on each of the 8 edges (`spring-cloud-gateway` on routes, `http-client` on code edges, `spring-ai` on genai-service→openai; there is no edges hint and no Istio manifest) and the 17 sources not read (#23).

Not gaps: Spring Cloud LoadBalancer retries stay off (`spring.cloud.loadbalancer.retry.enabled` is not set), so the `@LoadBalanced` clients add ×1 layers, as expected before #37.

### Where the code edges overstate (#37 hand check)

| Value | Why it is higher than the real per-request bound | Follow-up |
| --- | --- | --- |
| customers-service, visits-service at least ×2 | Was ×3 until #58: the composite `GET /api/gateway/owners/{id}` path (×1) comes from the gateway's own controller, not a route, and was added to the route (×2, POST retried). Since ADR 0022 the controller's handler `ApiGatewayController#getOwnerDetails` is one alternative of `requests of api-gateway` next to the routes, so A1 takes the max, ×2, which is the real bound. | fixed (#58, ADR 0022) |
| vets-service ×1 (was at least ×2) | Was ×3 before #48 (vets route ×1 plus genai route ×2 summed); now the max of the two routes. genai-service→vets-service runs once at startup (`@EventListener` on `ApplicationStartedEvent`), not per request; without it vets-service is ×1. Since #54 it is a note, not an edge, and vets-service is ×1. | fixed (#54) |

Both are upper bounds that stay safe (never lower than the real value); no false positive at WARN or ERROR follows from them, since A1 stays below the limit of 10 on those services. The ERROR on `openai` does not depend on them: it takes genai-service's ×2 from its gateway route alone.

## Spring AI and the LLM provider (#19)

The issue gave three hypotheses for genai-service. Each was checked against the petclinic sources at the pinned commit and the Spring AI 2.0.0-M1 sources (`OpenAiChatModel.java`, `SpringAiRetryAutoConfiguration.java`); the retry behaviour is the one `SpringAiRetryOracleTest` shows on the real beans.

**1. Amplification ×22 at the provider: confirmed as the bound, not as the expected count.** The gateway route tries `POST /chatclient` twice and Spring AI tries each model call 11 times, so A1 reports at least ×22 (at least, because the number of model calls per request is `UNKNOWN`). In practice the gateway rarely retries: `PetclinicChatClient.exchange` (`PetclinicChatClient.java:58-70`) catches every exception, including the one Spring AI rethrows after its last try, and answers 200 with "Chat is currently unavailable". The gateway's `Retry` filter retries `POST` only on `503` and on `IOException` / `TimeoutException`, so it sees a provider outage only if genai-service itself fails (a connection reset, an instance that dies mid-call), and the 10 s TimeLimiter answers on its own without a retry (#31). So a provider outage normally costs 11 tries per model call, and ×22 when genai-service also drops the connection. Both are above the limit, so the ERROR is right either way. A1 assumes fail-close by design and does not read `exchange`'s catch-all; the same holds for the `getOwnerDetails` fallback.

**2. Abandoned work: confirmed, but no finding reports it.** The gateway gives up after 10 s: `genaiCircuitBreaker` caps each try and `defaultCircuitBreaker` caps all of them, and the default breaker forwards to `/fallback`. Spring AI keeps going: with the defaults it waits 2 + 10 + 50 + 7 × 180 = 1,322 s (about 22 minutes) between its 11 tries, plus the tries themselves, whose read timeout is not collected. `exchange` is a blocking method, so nothing stops it when the gateway disconnects. A2b gives no finding: on genai-service→openai the callee is external with no deadline (ADR 0019), and on api-gateway→genai-service the callee's deadline is `UNKNOWN` (no edges hint, ADR 0009). What-if, not part of the report above: with `deadline: 10s` in an edges hint for genai-service, A2a on genai-service→openai reports `WARN budget at least 1322 s (backoff alone) > deadline 10 s, at most 2 of 11 tries fit` (4 error, 5 warn, 16 info). Before #112 it said `cannot evaluate`, because the per-try timeout is unknown, although the backoff alone is longer than the deadline.

**3. Tool calls: Spring AI does not repeat them, a retry above it does.** `OpenAiChatModel.internalCall` wraps only the HTTP call in the `RetryTemplate` (2.0.0-M1, line 198). Tool calls run after the response (line 243), and the tool results go back to the model in a new `internalCall`, which is a new model call with its own 11 tries. So a failed model call never reruns the tools of an earlier round. A gateway retry of `POST /chatclient` starts the whole conversation again: the model can ask for `addOwnerToPetclinic` or `addPetToOwner` a second time, which posts to customers-service again. Plimsoll does not show this path: the tool calls are not edges (their host comes from `DiscoveryClient`, see gaps), and nothing links them to the model edge. Filed as #110 (`later`).

## Traces (#114)

The configured graph was compared with traces of a real run (ADR 0020). The report with `--traces` is in [`petclinic-traces-report.md`](petclinic-traces-report.md), the trace file is [`petclinic-traces.jsonl`](petclinic-traces.jsonl).

**Capture.** The pinned commits above, built with `./mvnw -DskipTests package`, run as jars on JDK 25 without Docker: config-server (`native` profile on the config repository checkout), discovery-server, customers-, vets-, visits-service and api-gateway. genai-service was not started (it needs an OpenAI key). Each JVM ran the OpenTelemetry Java agent 2.34.0 with `OTEL_TRACES_EXPORTER=logging-otlp` (one OTLP JSON `ResourceSpans` per log line), `OTEL_TRACES_SAMPLER=always_on`, metrics and logs off, and petclinic's own Micrometer tracing off (`management.tracing.enabled=false`), so each request is traced once. The agent took `service.name` from `spring.application.name`, which matches the graph, including the names set in the config repository. Traffic through the gateway on port 8080, twice: `GET /api/customer/owners`, `/api/customer/owners/1`, `/api/vet/vets`, `/api/gateway/owners/1`, `/api/gateway/owners/6`, `/api/visit/pets/visits?petId=7,8`, `POST /api/customer/owners`, `POST /api/visit/owners/1/pets/1/visits` (all 200 or 201). Then customers-service was stopped and, while the gateway still had its instance, three rounds of `POST /api/customer/owners` (503), `GET /api/customer/owners/1` (503) and `GET /api/gateway/owners/1` (500).

**Trimming.** The log lines were wrapped as `{"resourceSpans":[…]}`, one batch per line. Kept: the 40 traces with a server span in api-gateway that is not an actuator call (Eureka heartbeats, registry fetches and config fetches dropped), 212 spans. Removed: resource attributes other than `service.name` and `telemetry.*`, the span attributes `thread.*` and `user_agent.original`; the machine's LAN address is replaced by `10.0.0.1`. The untrimmed capture (348 traces, 616 spans) gives the same findings and the same observed figures; its notes add the Eureka and config server spans.

```bash
java -jar plimsoll-cli/target/plimsoll.jar analyze --format=MARKDOWN spring-petclinic-microservices --traces petclinic-traces.jsonl
```

**Result: 4 error, 4 warn, 16 info, as without traces** (18 info before #54). No PLM-C3: every call between services in the traces is an edge of the graph. No PLM-C4: at most two tries per request on api-gateway→customers-service (the outage, below) and one on every other edge, within every bound that is known. A1 adds what was observed:

| Service | A1 | Observed |
| --- | --- | --- |
| customers-service | at least ×2 | up to ×2; up to 2 tries per request on api-gateway→customers-service |
| visits-service | at least ×2 | up to ×1; up to 1 try per request on api-gateway→visits-service |

The two code edges into customers- and visits-service have no fanout (ADR 0009), so A1 also names their tries per request. The trace confirms the fanout of 1 that A1 assumed for `GET /api/gateway/owners/{id}`: one call to customers-service, then one to visits-service for all pets. Two graph edges have no call: api-gateway→genai-service and genai-service→openai (genai-service not running). genai-service→vets-service, a startup call, was a third until #54 made it a note. vets-service at ×1 gets no A1 finding, so its observed ×1 is not shown.

**Hand check of the outage.** During the outage each `POST /api/customer/owners` made 2 tries to the stopped instance (connection refused) and each `GET` 1, as the gateway's `Retry` filter says (`retries: 1`, `methods: POST`) and as the A3 ERROR on api-gateway→customers-service reports ("2 tries"). `GET /api/gateway/owners/1` made 1 try through the `@LoadBalanced` WebClient, which does not retry. None of these tries reached a server span, and with `eureka.instance.prefer-ip-address: true` the client span's `server.address` is the instance's IP, which names no service. Until #119 they were only the note "12 client spans to 10.0.0.1", and tries per request on api-gateway→customers-service stayed 1. Since ADR 0021 the endpoint `10.0.0.1:53459` links them: customers-service's server spans before the outage were served at it, and no other service's were. So the 12 client spans count as tries to customers-service, the note names the client and the server span that linked them, and A1 shows up to 2 tries per request, the gateway's configured 2. No PLM-C4 follows, because the code edge `GET /owners/{ownerId}` into customers-service has an `UNKNOWN` fanout, so the edge's bound is not known; a gateway retrying more than configured would show in the A1 detail, not as a finding.

| Gap | In this capture | Follow-up |
| --- | --- | --- |
| Tries that never reached the callee were not counted when `server.address` is an instance address | the 12 tries during the outage were a note; since #119 they count by the endpoint customers-service served (up to 2 per request) | #119 (fixed, ADR 0021) |
| Database client spans were listed as client spans that reached no service | 42 (customers), 7 (vets), 9 (visits) JDBC spans in Notes; since #120 Coverage counts them as `not calls: database (58 spans)` | #120 (fixed) |
| A sample, not a bound | one run with sequential requests; observed ×1 everywhere, far below A1, says nothing about a failure that did not happen | by design (ADR 0020) |

## Takeaways

- The collectors, idempotency and ADR 0009 rules work end to end on a real repository with no hand-written input, and every reported number traces to a `file:line` or a sourced default.
- On petclinic, the most useful finding is A3: POSTs retried by a gateway-wide default filter. Since #19, the A1 ERROR at `openai` is the second: Spring AI's defaults alone give 11 paid tries per model call and about 22 minutes of backoff, long after the gateway has answered.
- Traces of a real run (#114) show no call the collected graph misses and nothing beyond its bounds. Under an outage the tries that matter most never reach a server span; since #119 they are still counted when the same traces show which service the address belonged to.
- Most of petclinic's resilience lives in code (programmatic breakers, client calls), not in YAML. That is where the v0.1 collectors see least.
