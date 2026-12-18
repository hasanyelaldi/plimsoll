# 0023 Hosts chosen in branches

- Status: accepted
- Date: 2026-12-18
- Issue: #137
- Amends: ADR 0022 (Request handlers as alternatives)

## Context and problem statement

`ClientCallScanner` folds a request's URI from literals, `+`, variables, fields and one-`return` helpers (#37,
#55). A local variable is folded from its initializer only. TrainTicket picks a host in branches:

```java
String requestUrl = "";
if (tripId.startsWith("G") || tripId.startsWith("D")) {
    requestUrl = travel_service_url + "/api/v1/travelservice/trip_detail";
} else {
    requestUrl = travel2_service_url + "/api/v1/travel2service/trip_detail";
}
restTemplate.exchange(requestUrl, ...);
```

The initializer `""` has no host, so 12 such requests stay notes ("host computed at run time"). One request makes
one of the calls, so the edges are alternatives. But a request that a request handler reaches is already in the
choice `requests of <service>` (ADR 0022), and an edge has one choice only.

Per target, summing the branches gives the same figure as taking the most: the branches go to different services.
They differ at services both branches reach further down. In TrainTicket travel and travel2 call the same route,
train and seat services, so a sum counts those twice.

## Decision drivers

- A1 stays an upper bound; branches may be counted together, never dropped.
- Provenance: each edge names the assignment it comes from (`file:line`).
- Same input, same report; requests without a branching local are unchanged.

## Considered options

1. **One edge per value, summed within the handler.** Small, still a bound, but double counts shared descendants,
   and the edges are not alternatives as the issue asks.
2. **Split each handler that reaches a branching request into one alternative per value.** Chosen.
3. **Nested choices in the model.** A choice inside an alternative changes `Edge` and A1 for one collector case.

## Decision outcome

**Values.** A local of the enclosing method that is assigned in that method (`x = ...`) has the values: its
initializer, unless absent, `""` or `null`, and each assignment's right-hand side, in source order. Order and
reachability of the assignments are not analysed. When every value folds to a host, the request gives one
`ClientCall` per value, each with a `branch` label such as `requestUrl at RebookServiceImpl.java:297`. If one
value has no host, is a compound assignment (`+=`), or depends on another local assigned in several places, the
request stays one request with an `UNKNOWN` host, and the evidence names every assignment and the reason.

**Alternatives.** A request handler `h` that reaches branching requests is replaced, in the alternatives of
`requests of <service>`, by one alternative per combination of their values: `h, requestUrl at
RebookServiceImpl.java:297`. An edge is in each of those alternatives in which one of its requests is made: an
edge of a request that does not branch is in all of them. Above 16 combinations for one handler, the handler is not
split; its branches are summed, as in option 1, with a note. A branching request no handler reaches gives edges in
the choice `branches at <file:line>`, each an alternative of its own.

No core change: the alternatives are those of ADR 0022.

### Consequences

- The 12 TrainTicket notes become edges where every value folds to a known host; at shared descendants A1 counts
  one branch, not both. The TrainTicket report is regenerated when the testbed is next checked out.
- Combinations of independent branches are taken as independent, even when they test the same condition
  (`tripId.startsWith("G")` twice); this may count more, never less.
- A local assigned before the request and again after it still counts both values; the evidence lists them.
