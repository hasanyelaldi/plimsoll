# 0022 Request handlers as alternatives

- Status: accepted
- Date: 2026-12-14
- Issue: #131 (also #58)
- Amends: ADR 0012 (Alternative edges in amplification)

## Context and problem statement

PLM-A1 assumes that one request to `u` makes every call on `u`'s outgoing edges, except for the edges of one
`choice` (ADR 0012), which are alternatives. Only a Spring Cloud Gateway's routes form a choice. Edges found in
code (#37) have none, because which inbound request triggers them was not known.

Since #55 TrainTicket has 128 code edges, and the sum over-counts badly. `ts-travel-plan-service` calls
`ts-route-plan-service` once from each of three request handlers, `getCheapest`, `getQuickest` and
`getMinStation` (`TravelPlanServiceImpl.java:258, 270, 283`). One request of travel-plan runs one handler, so it
makes one of these calls, but A1 counts all three. The factor of 3 compounds down the chain, and
`ts-config-service` is reported at least ×3105.

petclinic has the reverse case (#58). `ApiGatewayController.getOwnerDetails` calls customers-service and then
visits-service. It is one alternative to the gateway's routes, but A1 adds its edges on top of the route choice.

ADR 0012 named the missing piece: an alternative made of several edges.

## Decision drivers

- A1 stays an upper bound. An edge may be counted in too many alternatives, never in too few.
- Provenance (principle 2): which handler an edge belongs to is a value with evidence, the handler's `file:line`.
- Same input, same report (principle 5). Graphs without code edges, and hand-written specs that do not use the new
  field, are unchanged; the acceptance test must not move.
- No new dependency: the call graph is the same name-based JavaParser analysis `ClientCallScanner` already does.

## Considered options

1. **Keep the sum and say so in the A1 detail.** Honest, but the figures stay unusable on real repositories.
2. **One choice per service whose alternatives are its request handlers.** Each handler sums the edges it can
   reach; A1 takes the most over the handlers. This is chosen.
3. **An operation-level graph** (a node per service and inbound operation). Rejected in ADR 0012 as too large; it
   stays the model for the performance what-if (module 2).
4. **Give each code edge its own choice.** Wrong: calls one handler makes in sequence would become alternatives,
   and A1 would drop below the real worst case.

## Decision outcome

**Model.** `Edge` gets `Val<Set<String>> alternatives`: the alternatives of its `choice` it belongs to. It is
`null` when the edge is an alternative of its own, as every edge of a choice is under ADR 0012. An edge in several
alternatives counts in each. In a hand-written spec an edge with a `choice` may say `alternatives: [a, b]`.

**Formula.** Per target `v`:

```
R_v(u) = Σ over edges e of u without a choice   E(e) × fanout(e) × R_v(e.to)
       + Σ over choices c of u   max over alternatives a of c   Σ over edges e in a   E(e) × fanout(e) × R_v(e.to)
```

An edge of `c` without `alternatives` is an alternative of its own, so ADR 0012's routes give the same result.
Without choices this is still the sum over every path.

**Sources.**

- The request handlers of a module are its methods annotated `@RequestMapping`, `@GetMapping`, `@PostMapping`,
  `@PutMapping`, `@DeleteMapping` or `@PatchMapping`. A handler is named `<Class>#<method>`, with the
  annotation's `file:line` as its evidence.
- A code edge belongs to every handler from which its calling method can be reached. Reachable means through calls
  in the module, matched by method name and number of arguments, whatever the receiver. Matching by name
  over-approximates: an edge may land in more handlers than it really runs in, which keeps the bound. A depth limit
  (8, as in `ClientCallScanner`) caps the search; past it, the edge belongs to every handler.
- All code edges of a service with at least one handler form one choice, `requests of <service>`. An edge that no
  handler reaches (a scheduled job, a listener, a startup call) stays outside the choice and is summed, as today;
  #54 decides whether startup calls count at all.
- A Spring Cloud Gateway's routes join the same choice. Each route is an alternative of its own, and each of the
  gateway's own handlers is another (#58). The choice of a gateway is then named `requests of <gateway>` instead
  of `routes of <gateway>`.
- Edges from an edges hint keep their current behaviour: a hint names the calling method, so a later change can
  place them the same way.

**Report.** The A1 detail names the alternative that gave the maximum, e.g. `max over 3 alternatives of requests
of ts-travel-plan-service (TravelPlanServiceImpl#getCheapest)`. An edge's `alternatives` value is listed with its
evidence, like `choice`. An `UNKNOWN` value on any edge of any alternative still makes the result a lower bound
(ADR 0012).

### Consequences

- TrainTicket: travel-plan counts one of its three route-plan calls per request. The chain figures drop by the
  factor that alternatives contributed. Fanout stays `UNKNOWN` on code edges, so the figures stay "at least".
- petclinic: `getOwnerDetails` becomes one alternative of `requests of api-gateway`, next to the routes, which is
  what #58 asks for. The figures at customers-service and visits-service no longer add the controller's calls to
  the worst route. They stay "at least" while the controller edges' fanout is `UNKNOWN`.
- A gateway's choice is renamed, so reports that showed `routes of <gateway>` change in that text.
- The name-based call graph is wrong when a module has two methods of one name and arity that do different
  things. It errs toward more edges per handler, which keeps the bound, and the evidence names the handler, so a
  wrong placement can be checked.
- Calls through another module's client library (a shared `ts-common` client) are not followed. That is no change
  from today: such calls are not edges.

## Implementation plan

1. `Edge.alternatives`, the spec field, and the A1 formula in the core, with a property test. With no
   `alternatives`, A1 must equal ADR 0012's result.
2. The handlers and call graph in `ClientCallScanner` (`ClientCall.handlers`), and `HttpClientCollector.discover`
   sets `choice` and `alternatives`.
3. The gateway's routes join its handlers' choice. Then regenerate and hand-check the TrainTicket and petclinic
   reports.
