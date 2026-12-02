package io.github.hasanyelaldi.plimsoll.model;

/** Where a configuration value came from. */
public enum Source {
    /** Written in a config file; evidence is {@code file:line}. */
    EXPLICIT,
    /** Taken from a library's documented default; evidence is the doc URL. */
    LIBRARY_DEFAULT,
    /** Proposed by an LLM; never used silently. */
    INFERRED,
    /**
     * Counted in traces of the running system (ADR 0020): a sample, never a bound. Evidence is
     * {@code <file>:<line> (trace <traceId>, span <spanId>)}. Never stored in a {@code ServiceGraph} field.
     */
    OBSERVED,
    /** Not known. The value is {@code null}; analyses must not guess it. */
    UNKNOWN
}
