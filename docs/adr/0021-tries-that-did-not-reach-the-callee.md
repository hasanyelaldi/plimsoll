# 0021 Tries that did not reach the callee

- Status: accepted
- Date: 2026-12-09
- Issue: #119
- Amends: ADR 0020 (Services and calls, Figures)

## Context and problem statement

ADR 0020 counts a try when it reached the callee, i.e. when a server span of B is under A's client span. Without
one, the client span's `server.address` names the callee only when its first label is a service of the graph, as
Kubernetes and Istio hosts are. Anything else is a note.

The petclinic capture (`findings/petclinic.md`, section Traces) shows where this falls short. Behind Eureka with
`prefer-ip-address: true`, a client span's `server.address` is the instance's IP and `server.port` a random port.
When customers-service was stopped, each `POST /api/customer/owners` made 2 tries (the gateway's `Retry` filter),
and neither reached a server span. Plimsoll listed them as "12 client spans to 10.0.0.1, which names no service of
the graph", and tries per request on api-gateway→customers-service stayed 1.

The tries an outage causes are the ones this analysis is about. A trace of an outage shows them only as client
spans that never reached the callee.

The same files often say who the address belongs to. Before the outage, customers-service's server spans carry
`server.address` `10.0.0.1` and `server.port` `53459`: the HTTP semantic conventions take them from the `Host`
header, which is the address the client used.

## Decision drivers

- No network, no service registry, no DNS (ADR 0002). Whatever links an address to a service must come from the
  files given.
- Provenance (principle 2): a try counted this way names the span that shows it, and the report says by which
  address it was linked.
- Same input, same report (principle 5). The mapping must not depend on the order of files or spans.
- A trace is a sample (ADR 0020). A figure stays a lower bound and never changes the graph.
- An address a service no longer has (a recycled pod IP, a port reused by another process) must not be credited to
  the wrong service silently.

## Considered options

1. **Keep ADR 0020 as it is.** Unreached tries stay notes.
2. **Endpoints from server spans in the same files.** An address and port that server spans of exactly one graph
   service were served at names that service.
3. **`peer.service`, or the route id of a gateway server span.** `peer.service` is set by hand or by some agents
   only, and the route id says where the gateway meant to go, not whether a try was made.
4. **A mapping file given by the user** (`--endpoint 10.0.0.1:53459=customers-service`). Correct when given, but a
   hand-written input for what the traces already say.

Option 2 is chosen. Option 4 can be added later for addresses no server span shows.

## Decision outcome

**Endpoints.** Every server span of a graph service with a `server.address` gives the endpoint
`<server.address>:<port>`. The port is `server.port`, or the default port of `url.scheme` (80 for `http`, 443 for
`https`) without one; with neither, the span gives no endpoint. An endpoint is taken from all files read, across
traces.

- An endpoint given by server spans of exactly one graph service **names** that service.
- An endpoint given by server spans of two or more graph services is **ambiguous**: it names none of them, and a note
  lists the services with the first span of each.

**Calls.** The callee of a client span in A is found in this order:

1. the nearest server spans of graph services under it (ADR 0020, unchanged);
2. the first label of its `server.address`, when it names a service of the graph (ADR 0020, unchanged);
3. its own endpoint, formed as above from `server.address` and `server.port`, when that endpoint names a service
   B ≠ A. This is new.

A call found by step 3 is a try that did not reach B. Like every call, it counts once in the tries per request on
A→B. It also counts once in the observed amplification at B. A1's `L(v)` assumes that every try reaches v and fails
(fail-close), so a try made to v counts there whether it arrived or not. Its evidence is the client span. PLM-C3 and
PLM-C4 read it as any other call.

**Report.** One note per caller and endpoint says how many client spans were linked by it, e.g.
`api-gateway: 12 client spans to 10.0.0.1:53459 counted as calls to customers-service, which served that address
(first: <evidence of the client span>; served: <evidence of the first server span>)`. Client spans whose endpoint
names no service, or an ambiguous one, stay notes as in ADR 0020.

### Consequences

- In petclinic, the outage tries are counted: tries per request on api-gateway→customers-service and the observed
  amplification at customers-service become 2. No PLM-C4 follows there, because the code edge into
  customers-service has an `UNKNOWN` fanout; the A1 detail shows the 2.
- An address that belonged to another service in a different run is still linked if only that service showed it in
  the files. Traces from one run, as the Collector writes them, keep this rare; the note names the server span used,
  so a wrong link can be checked.
- A try that never reached a server span has no route, so its operation is the client span's method, as in step 2.
- Nothing changes without traces, and reports whose traces have no such client spans are byte-identical.
- Addresses behind a shared ingress or a node port can be served for several services: they are ambiguous and stay
  notes.
