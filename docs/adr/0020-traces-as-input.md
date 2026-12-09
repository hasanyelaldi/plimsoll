# 0020 Traces as an input: observed calls next to the configured graph

- Status: accepted
- Date: 2026-12-01
- Issue: #114
- Amended by: ADR 0021 (tries that did not reach the callee, #119)

## Context and problem statement

Plimsoll builds the service graph from configuration and code. Some things are not there:

- **Calls whose host is computed at run time.** These are notes, not edges (#37). In petclinic, the
  `AIDataProvider` calls from genai-service to customers-service take their host from `DiscoveryClient`.
- **Fanout.** In a collected graph without hints, fanout is always `UNKNOWN` (ADR 0009). A1 then counts it as 1 and
  tags the finding `depends-on-unknown`.
- **Layers no collector reads.** A retry in a library Plimsoll does not model, or a mesh it was not given the
  manifests of, leaves the bound too low. PLM-C1 only covers the mechanisms its patterns know.

Traces of the running system show calls as they happen. OpenTelemetry is the common format. Its HTTP semantic
conventions are stable: the client creates one span per attempt sent over the wire, and the server records the
matched route in `http.route`.

Traces are a sample. Sampling drops requests, and a trace shows the paths that the traffic of that day took. A
value seen in traces says "at least this much happened". It never says "at most this much can happen", which is
what A1 states.

## Decision drivers

- No network calls (ADR 0002, CLAUDE.md). Plimsoll reads trace files that someone exported.
- Every value carries provenance (ADR 0003, principle 2). A value from a trace says which file, which trace and
  which span.
- A1 is an upper bound (CLAUDE.md, A1). Nothing observed may lower it, or replace a value it depends on.
- The same input gives the same report (principle 5). Traces come with timestamps and unordered batches, so the
  report must not depend on their order.
- Specs and analyses without traces give byte-identical reports.

## Considered options

1. **Traces build the graph.** Edges come from traces and layers from configuration.
2. **Traces next to the graph.** The graph stays the configured one. Traces are compared with it, and their figures
   are shown next to its figures.
3. **Observed values in the graph.** Observed fanout and edges replace `UNKNOWN` or missing values, like the
   effective configuration of ADR 0016 replaces declared values.

Option 1 loses every call the sample did not hit, and a rarely used retried POST is exactly what A3 is for.
Option 3 would make A1 a bound over a sample: with an observed fanout of 2 where the real fanout can be 5, the
report would show a figure that is too low and look certain. ADR 0016 can replace values because a dump states a
setting, while a trace states one occurrence. Option 2 is chosen.

## Decision outcome

**Input.** `plimsoll analyze <spec-or-dir> --traces <file>`, repeatable. A file is OTLP JSON (OTLP 1.x, "JSON
Protobuf Encoding"). That is either one `TracesData` / `ExportTraceServiceRequest` object, or newline-delimited
objects, one per batch, which is what the Collector's `file` exporter writes by default. Trace and span ids are hex
strings, and span kinds are integers (2 server, 3 client). Anything else is invalid input (exit code 2). Spans are
grouped by trace id across all files, and every derived figure is sorted, so the order of files, batches and spans
does not matter.

**Provenance.** A new `Source.OBSERVED`: a value counted in traces, a sample, never a bound. Its evidence is
`<file>:<line> (trace <traceId>, span <spanId>)` for the span that gives the figure (for a maximum, the first such
span in `(traceId, spanId)` order). ADR 0013 places a SARIF result on that file line as for any evidence. An
`OBSERVED` value is shown in findings and in the report. It is never stored in a `ServiceGraph` field, so no rule
reads it as a configured value.

**Services and calls.**
- A span belongs to the service in its resource's `service.name`. Names match Plimsoll's service names exactly
  (`spring.application.name`, the hint's `service:`, a spec key). The OpenTelemetry Spring Boot starter and agent
  default `service.name` to `spring.application.name`. Names that match nothing are listed in Coverage.
- A **call** from A to B is a client span in A with a server span in B under it, with A ≠ B. Between them there may
  be spans of names that match no service, such as the client and server spans of Envoy sidecars when the mesh
  traces. These are passed through, so the nearest server span of a graph service is the callee. Its operation is the
  server span's `http.request.method` and `http.route` (`http.method` before semconv 1.23), or the method alone
  without a route.
- A client span with no server child (callee not instrumented, external, or the try never reached it) is a call to
  its `server.address` (`net.peer.name` before 1.23). It is counted only when that host's first label names a
  service of the graph, as Istio hosts do; otherwise it is a note.
- Messaging spans (producer, consumer) are not read: queue consumers are out of scope.

**Figures.**
- **Tries per request on an edge**: for one server span of A (a request A serves), the number of server spans in B
  that are callees of client spans A made while serving it. This counts every try that reached B through any layer
  (application retries, client retries, a sidecar's retries), each try once. Tries that never reached B are not
  counted, so the figure is a lower bound. `http.request.resend_count` on the client spans tells retries apart from
  separate calls, and it counts redirects too.
- **Observed amplification**: for one entry server span (a trace root, or a server span of an entry service whose
  parent is not in the trace), the number of server spans in v under it. This is A1's `L(v)` as it happened for that
  request.
- Each figure is the maximum over the requests in the traces, with the span that gave it.

**Rules.**

| Rule | What it reports |
| --- | --- |
| PLM-C3 Observed call not in the graph | A call A→B in traces with no edge A→B in the graph: `WARN`, one finding per pair, with the number of calls and the first three spans as evidence. A configured edge that no trace shows is a note: absence in a sample is weak evidence. |
| PLM-C4 Observed more than the graph allows | Observed tries per request on an edge above `E × fanout` when both are known, or observed amplification at v above A1's `L(v)` when it is known and finite: `WARN`. A layer, a call or a fanout is missing from the graph. Both values come with their evidence. |
| A1 | Unchanged figure and severity. The detail adds "observed up to ×n" at v when traces show v. With fanout `UNKNOWN`, it also adds the observed tries per request on the edges into v. |

C3 and C4 are coverage rules, like C1 and C2. They say the graph is incomplete, not that the system is unsafe.

### Consequences

- A1, A2, A3, A4 and A5 compute exactly what they did. A report with traces differs only by C3, C4, the A1 detail,
  Coverage and notes.
- Traces from normal traffic show few retries, because retries need failures. Observed amplification is useful
  under fault injection (#26), and this input is what #26 can count with.
- A wrong `service.name` (a missing `spring.application.name`, a deployment override) shows up as C3 findings and
  as unmatched names in Coverage. It is not silently corrected.
- Sampling that keeps some spans of a trace and drops others (tail sampling by span) can split a call: a client span
  without its server child falls back to `server.address`. Head sampling, which keeps or drops whole traces, does
  not.
- Proxy spans are passed through, never counted: a sidecar's retries show up as extra server spans in the callee,
  not as proxy spans. Not modelled: gRPC status conventions, metrics (`upstream_rq_retry`), and logs.
