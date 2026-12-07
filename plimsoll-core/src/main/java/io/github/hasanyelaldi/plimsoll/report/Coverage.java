package io.github.hasanyelaldi.plimsoll.report;

import io.github.hasanyelaldi.plimsoll.model.UnreadSource;
import java.util.List;

/**
 * Where the graph came from and how far that looked, so that a reader can tell a layer that is absent from one
 * that was never searched for. Printed as given; callers sort it. Empty lists print no subsection.
 *
 * @param source        where the graph came from, e.g. {@code hand-written spec}
 * @param services      per service, the files that were read
 * @param manifests     Istio manifests read for the whole graph
 * @param edges         per edge, the layer kinds searched for and the ones found
 * @param unreadSources configuration referred to or shipped but not read
 * @param traces        trace files read (ADR 0020); empty without {@code --traces}
 */
public record Coverage(String source, List<ServiceSources> services, List<String> manifests, List<EdgeSearch> edges,
        List<UnreadSource> unreadSources, List<TraceFile> traces) {

    public static final Coverage SPEC = new Coverage(
            "hand-written spec; every layer is taken as written, nothing was collected",
            List.of(), List.of(), List.of(), List.of());

    public Coverage {
        services = List.copyOf(services);
        manifests = List.copyOf(manifests);
        edges = List.copyOf(edges);
        unreadSources = List.copyOf(unreadSources);
        traces = List.copyOf(traces);
    }

    public Coverage(String source, List<ServiceSources> services, List<String> manifests, List<EdgeSearch> edges,
            List<UnreadSource> unreadSources) {
        this(source, services, manifests, edges, unreadSources, List.of());
    }

    /** This coverage with {@code traces} as the trace files read. */
    public Coverage withTraces(List<TraceFile> traces) {
        return new Coverage(source, services, manifests, edges, unreadSources, traces);
    }

    /**
     * @param file      as named in evidence
     * @param traces    distinct trace ids in the file
     * @param spans     spans in the file
     * @param unmatched {@code service.name}s that name no service of the graph, sorted, each with its span count,
     *                  e.g. {@code istio-proxy (4 spans)}; their spans are passed through, never counted
     * @param notCalls  client spans of graph services that are not calls between services, per kind, e.g.
     *                  {@code database (42 spans)} for spans with {@code db.system}; read, never a call
     */
    public record TraceFile(String file, int traces, int spans, List<String> unmatched, List<String> notCalls) {
        public TraceFile {
            unmatched = List.copyOf(unmatched);
            notCalls = List.copyOf(notCalls);
        }

        public TraceFile(String file, int traces, int spans, List<String> unmatched) {
            this(file, traces, spans, unmatched, List.of());
        }
    }

    /** @param read files and directories read for {@code service}; empty when the directory has no module for it */
    public record ServiceSources(String service, List<String> read) {
        public ServiceSources {
            read = List.copyOf(read);
        }
    }

    /**
     * @param operation the edge's operation, or {@code null}
     * @param searched  layer kinds the collectors looked for on this edge
     * @param found     layer kinds on the edge, outermost first
     */
    public record EdgeSearch(String edge, String operation, List<String> searched, List<String> found) {
        public EdgeSearch {
            searched = List.copyOf(searched);
            found = List.copyOf(found);
        }
    }
}
