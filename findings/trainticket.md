# Real run: TrainTicket (Istio defaults on real manifests)

Issue #28. Testbed choice: ADR 0005 (secondary testbed). The full generated report is in [`trainticket-report.md`](trainticket-report.md).

## Setup

| Input | Value |
| --- | --- |
| FudanSELab/train-ticket | `313886e99befb94be6cd45f085c98e0019f59829` (1 Nov 2022), Spring Boot 2.x, Spring Cloud Hoxton.SR12 |
| Plimsoll | `40205f9` (main after #46); report regenerated after #24 (A3 reads retry conditions, ADR 0014), #55, #131, #137, #49 and #51 (`a40d679`, main after #157), same command |

```bash
git clone https://github.com/FudanSELab/train-ticket.git
git -C train-ticket checkout 313886e99befb94be6cd45f085c98e0019f59829
./mvnw -q -DskipTests package
java -jar plimsoll-cli/target/plimsoll.jar analyze --format=MARKDOWN train-ticket
```

No file in TrainTicket was changed and no `edges-hint.yaml` was added. Exit code 1 before #24, 0 since. Two runs gave byte-identical output. The run takes about 5 s.

The first run, before #46, named every callee `${..._HOST:ts-...}` after the unresolved placeholder in the gateway's `lb://` URIs. No callee matched its module, so idempotency stayed `UNKNOWN` and the report was `0 error, 0 warn, 78 info`. #46 resolves a placeholder to its default. Everything below is after #46.

## Result (gateway routes only, before #55)

This section and the hand check below describe the run before code edges were resolved; [Code edges (#55)](#code-edges-55) re-runs it with them.

**0 error, 0 warn, 112 info** since #24; 34 error, 0 warn, 78 info before. The graph has one entry (`ts-gateway-service`) and 39 edges, one per gateway route, to 38 callees. Each edge has two layers:

1. `spring-cloud-gateway`: no `Retry` filter on any route, so 1 try.
2. `istio`: three Istio manifests were found and none has a VirtualService for these hosts, so every callee gets Istio's default policy (2 retries, so 3 tries).

| Rule | Count | Detail |
| --- | --- | --- |
| A1 | none above the limit | ×3 on 38 callees (`ts-auth-service` ×6 before #48), ×1 on the gateway |
| A3 `INFO` | 34 | POST routes retried 3 times by the Istio default, only when the request was not sent (`ERROR` before #24) |
| A2a `INFO` | 39 | cannot evaluate: gateway deadline `UNKNOWN` (per-try timeouts are unlimited since #38) |
| A2b `INFO` | 39 | cannot evaluate: callee deadline `UNKNOWN` |
| A4, A5, C1 | none | Istio backs off (25 ms base, jittered); only one layer retries; no mechanism from `kb/detectors` was found |

Coverage: 41 modules read (44 before #50, which no longer counts `old-docs/Json2Shiviz`, `old-docs/Lib/ms-monitoring-core` and `ts-common` as services), 3 Istio manifests read, 39 edges searched for `spring-cloud-gateway` and `istio`. There are 39 sources not read, all of them the `${..._HOST:...}` placeholders in the gateway routes.

After #37 (client calls in code) the findings are unchanged; the report gains 146 notes. The services call each other through `@LoadBalanced RestTemplate`s, but build the host with a helper (`getServiceUrl("ts-order-service")` returning `"http://" + serviceName`) that the scanner does not fold, so each request is a "host computed at run time" note instead of an edge (#55).

## Values used and their provenance

| Value | Result | Source | Evidence |
| --- | --- | --- | --- |
| Gateway `totalAttempts` | 1 | `EXPLICIT` | no `Retry` filter on the route or in `default-filters` (`ts-gateway-service/src/main/resources/application.yml`) |
| Istio `totalAttempts` | 3 | `LIBRARY_DEFAULT` | no VirtualService for the host; Istio 1.31 default, attempts 2 + 1 (`kb/defaults/istio.yaml`, verified by doc) |
| Istio `backoff`, `jitter` | 25 ms, true | `LIBRARY_DEFAULT` | same KB entries; Envoy's fully jittered back-off |
| Istio `multiplier`, `maxBackoff` | `UNKNOWN` | | Envoy's back-off has no fixed multiplier or cap on the minimum wait |
| Gateway `perTryTimeout` | unlimited | `LIBRARY_DEFAULT` | `response-timeout` not set; Gateway 5.0.x default (`GatewayTimeoutOracleTest`). TrainTicket runs Gateway 2.2.x (Hoxton); the KB has no entry for that version; since #51 the evidence and a note say so |
| Istio `perTryTimeout`, route timeout | unlimited | `LIBRARY_DEFAULT` | no VirtualService, so no route timeout (Istio 1.31 reference: "default is disabled") and the per-try timeout falls back to it |
| `idempotent` (34 routes) | false | `LIBRARY_DEFAULT` | a `POST` mapping of the callee reached by the route, e.g. `OrderController.java:37`; RFC 9110 (ADR 0008) |
| Callee names | e.g. `ts-order-service` | placeholder default | `lb://${ORDER_SERVICE_HOST:ts-order-service}`; a note says setting the variable changes the callee (#46) |
| `entry` (gateway) | true | ADR 0009 | a Gateway with routes is an entry |

### What stayed `UNKNOWN`

| Value | Why |
| --- | --- |
| `deadline` of every service | no `edges-hint.yaml`; ADR 0009 takes deadlines only from hints |
| `idempotent` on 5 routes | `ts-avatar-service` is Python (no module); `cancel`, `execute`, `train-food` and `verification-code` have only GET mappings, so they get no A3 finding, as expected |

## Hand check

Checked against the TrainTicket sources and manifests at the pinned commit.

| Finding | Verdict | Notes |
| --- | --- | --- |
| Istio default on every callee | correct for the input, but see the deployment caveat | `virtual-services-fault.yaml` routes only `ts-voucher-service`, which no collected edge calls. `trainticket-gateway.yaml` binds the ingress gateway only and is skipped (it does not apply to mesh traffic). No manifest sets `retries`, `timeout` or `outlierDetection`. |
| A3 on 34 POST routes | true positive in form, low risk in practice | POSTs do get up to 3 tries under the Istio default. But the default retries only on `connect-failure` and `refused-stream`, both before the upstream processes the request, and on `unavailable` and `cancelled`, gRPC statuses a REST call does not return. A duplicate side effect is therefore unlikely. Since #24 A3 reads the conditions (ADR 0014): `connect-failure` and `refused-stream` map to `not-sent`, the gRPC policies to no class, so each finding is `INFO`, "retried only when the request was not sent, 3 tries", and lists the classes with their Envoy source. |
| A1 ×3 per callee | correct | 1 (gateway) × 3 (Istio) per route. Below the limit, so there is no A1 finding and no per-class figure (#24); per class it would be ×3 for `not-sent` and ×1 for every other class. |
| A1 on `ts-auth-service` | correct since #48 | Two routes (`auth`, `auth-user`) go to it. A request takes only the first matching route (oracle), so the routes are alternatives and A1 reports ×3, "max over 2 alternatives of requests of ts-gateway-service" (ADR 0012; named `routes of` before ADR 0022). Before #48 it summed them to ×6. The two A3 findings are now located `ts-gateway-service→ts-auth-service (/api/v1/auth/**)` and `(/api/v1/users/**)`. |
| A2a / A2b `INFO` | correct to stay silent | No deadline is configured anywhere; the timeouts are known to be absent (#38). |
| C1 none | correct | No Resilience4j, Spring Retry, Feign, Hystrix or other listed mechanism in the poms or the code. |

**Deployment caveat.** The Istio manifests in `deployment/kubernetes-manifests/k8s-with-istio` (May 2021, images `0.0.4`) deploy the older architecture, which has no `ts-gateway-service`; there, `ts-ui-dashboard` routes requests. The gateway was added in August 2022 and is deployed by `quickstart-k8s`, which has no Istio. Plimsoll merges all manifests under the directory with all the code, so the 34 A3 findings (`INFO` since #24) describe a combination that the repository never deploys: the current gateway inside the 2021 mesh. If that gateway ran in a mesh with sidecar injection, the findings would hold. Filed as #49, fixed below in [Deployment variants (#49)](#deployment-variants-49).

## Code edges (#55)

40 of the 45 services declare a `@LoadBalanced RestTemplate` and build the host with a private helper, `getServiceUrl("ts-order-service")` returning `"http://" + serviceName`. Since #55 a call to a method of the same class whose body is a single `return` is folded with its arguments, so these requests become edges. The [report](trainticket-report.md) was regenerated with the same command.

**Result: 21 error, 224 warn, 554 info** (before: 0 error, 0 warn, 112 info). 167 edges instead of 39: the 39 gateway routes and 128 edges found in code. "Host computed at run time" notes went from 145 to 12.

| Rule | Count | Detail |
| --- | --- | --- |
| A1 `ERROR` | 21 | e.g. `ts-config-service` at least ×3105 (`ts-seat-service` ×1035), `ts-auth-service` at least ×216 |
| A5 `WARN` | 224 | paths with retries on 2 or more edges: the Istio default on every hop |
| A3 `INFO` | 87 | POST edges retried 3 times by the Istio default, only when the request was not sent (34 before) |
| A2a / A2b `INFO` | 295 / 167 | cannot evaluate: no deadline, and the RestTemplate layer's timeouts are `UNKNOWN`. Since #136 the evidence says why: every bean is a bare `builder.build()` with no timeout, so the request factory decides; on Spring Boot 2.3 that is Apache HttpClient when it is on the classpath (Nacos brings it transitively), which the poms do not show |

**Hand check.**

| Finding | Verdict | Notes |
| --- | --- | --- |
| Folded edges | correct | e.g. `ts-cancel-service→ts-order-service (GET /api/v1/orderservice/order/{orderId})` from `getServiceUrl("ts-order-service")` in `CancelServiceImpl`; the host's evidence names the helper's `return` line. |
| RestTemplate retries `UNKNOWN` | correct to stay unknown | TrainTicket runs Spring Boot 2.3.12 with Nacos discovery 2.2.7, which sends `@LoadBalanced` RestTemplate calls through Netflix Ribbon, not Spring Cloud LoadBalancer; no module declares spring-retry. The http-client layer of all 128 code edges is `UNKNOWN` with a note. Since #130 Plimsoll models the blocking Spring Cloud LoadBalancer path, which retries only with spring-retry on the classpath; TrainTicket declares none, so the layer stays `UNKNOWN` (and Ribbon is not modelled). |
| Istio ×3 per hop | correct for the input | No VirtualService for the code edges' hosts either, so each gets the default 2 retries (ADR 0014 conditions: `not-sent` only for POST, hence A3 `INFO`). |
| A1 `ERROR` on 21 services | real direction, over-counted size | The chain gateway → travel-plan → route-plan → travel / travel2 → seat → config gets ×3 per hop from Istio alone, so a deep call path does pass the limit of 10. But A1 sums edges from different request handlers of one service: travel-plan calls route-plan once from each of `getCheapest`, `getQuickest` and `getMinStation` (`TravelPlanServiceImpl.java:258, 270, 283`), and A1 counts all three for one request (×27 instead of ×9 at route-plan), compounding further down. Filed as #131, fixed below in [Request handlers (#131)](#request-handlers-131). The figures are also "at least" because every code edge has an `UNKNOWN` fanout (`getCheapest` loops over the route plan results and asks seat-service twice per result through `getRestTicketNumber`, `TravelPlanServiceImpl.java:98, 117, 120`). |
| A5 `WARN` on 224 paths | true positive in form | Every hop retries under the Istio default; with the RestTemplate layer `UNKNOWN`, the only retrying layer per edge is Istio. |

The 12 requests still unresolved build the URL in `if` / `else` branches (a local initialised to `""`, then assigned `travel_service_url + …` or `travel2_service_url + …`, e.g. `RebookServiceImpl.java:297`) or take it as a parameter.

## Request handlers (#131)

[ADR 0022](../docs/adr/0022-request-handlers-as-alternatives.md): a module's `@*Mapping` methods are its request handlers. A code edge belongs to every handler from which its calling method can be reached, matching calls by method name and number of arguments, and the code edges of one service form the choice `requests of <service>`. One request runs one handler, so A1 takes the most over handlers of what each one calls. The [report](trainticket-report.md) was regenerated with the same command.

**Result: 17 error, 224 warn, 558 info** (before: 21 error, 224 warn, 554 info). 122 of the 128 code edges belong to at least one handler; 25 to two and 2 to three (one service method called from several handlers). No handler search went past the depth limit.

| Service | Before | After | Why |
| --- | --- | --- | --- |
| `ts-route-plan-service` | at least ×27 | at least ×9 | gateway → travel-plan (Istio ×3), then one of `TravelPlanController#getByCheapest`, `#getByQuickest`, `#getByMinStation`, each calling route-plan once (Istio ×3): ×9. Before, all three were counted. Now below the limit: `INFO` |
| `ts-config-service` | at least ×3105 | at least ×513 | the same per-handler max at travel-plan, route-plan, travel, travel2, seat |
| `ts-station-service` | at least ×30942 | at least ×3564 | |
| `ts-auth-service` | at least ×216 | at least ×27 | |
| `ts-contacts-service`, `ts-inside-payment-service`, `ts-user-service` | ×36 / ×18 / ×36 | ×9 each | below the limit now: `INFO` |

**Hand check.**

| Finding | Verdict | Notes |
| --- | --- | --- |
| travel-plan → route-plan | correct | Three edges, one per handler; the A1 detail at route-plan says `max over 3 alternatives of requests of ts-travel-plan-service (TravelPlanController#getByCheapest)` (the first on a tie). |
| Edges outside the choice | correct | The 5 code edges no handler reaches are dead code: `OrderServiceImpl#queryForStationId` (order, order-other) and the preserve services' station lookups are called only from commented-out lines and tests, and `CancelServiceImpl#sendEmail` only from a commented-out line (`CancelServiceImpl.java:87`). They stay summed, as before. |
| Still above the limit | real direction | The deep chain gateway → travel-plan → route-plan → travel / travel2 → seat → config retries ×3 per hop under the Istio default, so 17 services stay above 10 with one handler per hop. Fanout stays `UNKNOWN`, so the figures stay "at least". |

## Hosts chosen in branches (#137)

[ADR 0023](../docs/adr/0023-hosts-chosen-in-branches.md): a URI local assigned in its method gives one request per value when every value folds to a host, and each request handler that reaches it becomes one alternative per value (per combination, at most 16; above that the handler's branches are summed with a note). The [report](trainticket-report.md) was regenerated with the same command (before #49 below).

**Result: 17 error, 244 warn, 634 info** (before: 17 error, 224 warn, 558 info). "Host computed at run time" notes went from 12 to 1: `PollThread#doPreserve` in wait-order takes the URL as a parameter.

| Service | Before | After | Why |
| --- | --- | --- | --- |
| `ts-travel-service`, `ts-travel2-service` | ×36 / ×27 | ×54 each | route-plan's `trip_detail` and `routes` requests (`RoutePlanServiceImpl.java:249/251, 342/344`) and admin-travel's requests now reach both, one alternative per branch |
| `ts-config-service`, `ts-order-service`, `ts-order-other-service` | ×513 | ×756 | the new travel / travel2 edges propagate; inside-payment now reaches order or order-other (`InsidePaymentServiceImpl.java:54/56`) |
| `ts-station-service` | ×3564 | ×5265 | same |

**Hand check.**

| Finding | Verdict | Notes |
| --- | --- | --- |
| Branch edges | correct | `RoutePlanServiceImpl.java:247-252`: `requestUrl` is `""`, then `travel_service_url + …` or `travel2_service_url + …` by the trip id's first letter; two edges, one per branch, each in its own alternatives of the handlers that reach it. The same pattern at `:342/344` (`path`) and `InsidePaymentServiceImpl.java:54/56`. |
| Rebook summed | upper bound, as designed | `RebookController#rebook` and `#payDifference` reach more than 16 combinations (four branching requests in `RebookServiceImpl`), so their branches are summed, with a note; this over-counts at rebook's callees. |
| Figures went up | correct direction | The requests were missing edges before; with them, more paths reach travel / travel2 and everything below. |

## Deployment variants (#49)

[ADR 0024](../docs/adr/0024-deployment-variants.md): a directory of workload manifests is a deployment variant; it comes with Istio when an Istio manifest is in it or above it. When one variant does, a caller deployed only by variants without Istio gets no Istio layer. `quickstart-k8s` deploys from `yamls/deploy.yaml.sample`, which `hack/deploy/utils.sh` turns into the `deploy.yaml` it applies, so `.yaml.sample` files count as workload manifests for variants (#148). The [report](trainticket-report.md) was regenerated with the same command.

**Result: 12 error, 159 warn, 565 info** (before: 17 error, 244 warn, 634 info). Five variants: `k8s-with-istio` (36 services of the graph, with the ingress `Gateway`), `k8s-with-jaeger` (35), `quickstart-k8s-pvc-nfs` (35), `quickstart-k8s/yamls` (42) and `old-docs/k8s` (33), the last four without an Istio manifest.

| Finding | Verdict | Notes |
| --- | --- | --- |
| `ts-gateway-service` and `ts-food-delivery-service` get no Istio layer | correct | Their only workloads are in `quickstart-k8s/yamls/deploy.yaml.sample` (`:781`, `:737`) and `sw_deploy.yaml.sample`; no variant with Istio deploys them. Every other caller is also deployed by `k8s-with-istio` and keeps the Istio default. |
| Every figure divided by 3 | correct for the input | The gateway's ×3 is gone from every path: station-service at least ×5265 → ×1755, route-plan ×9 → ×3. |
| 34 A3 `INFO` gone | correct | They were the gateway's POST routes under the Istio default (A3 `INFO` 97 → 63). |
| Still mixed | limitation | The code edges between other services still get the 2021 mesh's default, although the current code is deployed by `quickstart-k8s`, without Istio. Only the services that no variant with Istio deploys leave the mesh; choosing one variant (`--manifests`) was considered and left out of ADR 0024. |

## Library versions and new detectors (#51, #42)

Regenerated on `a40d679` with the same command. **Result: 12 error, 159 warn, 565 info, unchanged.** No figure or severity moved; the only differences are version marks.

| Check | Verdict | Notes |
| --- | --- | --- |
| Gateway defaults marked (#51) | correct | All 39 values taken from a Spring Cloud Gateway 5.0 default now say that the project uses 2.2, from the Hoxton.SR12 import at `pom.xml:157` ([ADR 0025](../docs/adr/0025-library-versions.md)), and one note for `ts-gateway-service` says the defaults may differ. |
| Istio defaults not marked | limitation | The 2182 values from Istio 1.31 defaults carry no mark: the manifests do not say which Istio version runs. |
| No new PLM-C1 (#42) | correct | `ts-ui-dashboard/nginx.conf` has one `proxy_pass` to one host, no `proxy_next_upstream` or `proxy_read_timeout` and no `upstream` block. There is no Kafka, Kong, Linkerd or Envoy Gateway configuration. |
| RabbitMQ listeners | not searched | `RabbitReceive` in ts-notification-service and ts-delivery-service; queue consumers are out of scope, and no detector looks for `@RabbitListener`. |

## Gaps (false negatives)

| Gap | Where in TrainTicket | Follow-up |
| --- | --- | --- |
| Service-to-service calls in code are not edges | `RestTemplate` calls in 70 files, e.g. preserve → order, seat, travel, …; since #55 128 of them are edges, 12 built in branches or from parameters stay notes | #37, #55 (fixed) |
| A1 sums code edges of different request handlers | travel-plan → route-plan from three handlers | #131 (fixed by ADR 0022) |
| Ribbon retries of `@LoadBalanced` RestTemplate | every code edge's http-client layer is `UNKNOWN` | #51, #130 |
| Version of the libraries | Gateway 2.2.x (Hoxton) and Istio `v1alpha3`, while the KB covers Gateway 5.0.0 and Istio 1.31 | #51 (the Gateway mismatch is reported; the Istio version is not read) |
| Manifests of several deployments mixed | `k8s-with-istio` (2021) and `quickstart-k8s` (2022) | #49 (fixed for services no variant with Istio deploys) |
| Modules that are not services | `old-docs/Json2Shiviz`, `old-docs/Lib/ms-monitoring-core`, `ts-common` (a library); since #50 directories with code and no Spring Boot application, hint or config file are notes | #50 (fixed) |

## Takeaways

- The Istio collector works end to end on real manifests. It skips gateway-bound VirtualServices, notes namespace-less short hosts and routes no edge calls, and applies the sourced mesh default everywhere else.
- The run found a real collector bug (placeholders in route URIs, #46), now fixed, and an A1 modelling flaw with alternative routes (#48), now fixed by ADR 0012.
- The largest risk on a real repository is not the math but the input: several deployment variants in one repository (#49, partly addressed by ADR 0024), and library versions other than the ones the KB was checked against (reported since #51 for Maven projects, not resolved).
