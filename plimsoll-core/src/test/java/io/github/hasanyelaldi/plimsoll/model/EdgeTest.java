package io.github.hasanyelaldi.plimsoll.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EdgeTest {

    /** Principle 5: the alternatives print and iterate in one order, whatever set they were given as. */
    @Test
    void alternativesAreSorted() {
        Edge e = new Edge("a", "b", "GET /x", Val.explicit(true, "x"), Val.explicit(1, "x"), List.of(),
                Val.explicit("requests of a", "x"), Val.explicit(Set.of("Ctl#c", "Ctl#a", "Ctl#b"), "x"));
        assertThat(e.alternatives().value()).containsExactly("Ctl#a", "Ctl#b", "Ctl#c");
        assertThat(e.alternatives().value().toString()).isEqualTo("[Ctl#a, Ctl#b, Ctl#c]");
    }
}
