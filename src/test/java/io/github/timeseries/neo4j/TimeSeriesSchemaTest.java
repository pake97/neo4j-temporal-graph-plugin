package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class TimeSeriesSchemaTest {

    @Test
    void keepsCallerOrderAndIsImmutable() {
        var s = new TimeSeriesSchema("Player", "playedMask", Arrays.asList("rebounds", "points"));
        assertEquals(List.of("rebounds", "points"), s.statistics());
        assertThrows(UnsupportedOperationException.class, () -> s.statistics().add("x"));
    }

    @Test
    void rejectsInvalidDefinitions() {
        assertIae("label", () -> new TimeSeriesSchema("", "m", List.of("a")));
        assertIae("label", () -> new TimeSeriesSchema(null, "m", List.of("a")));
        assertIae("maskProperty", () -> new TimeSeriesSchema("P", " ", List.of("a")));
        assertIae("at least one", () -> new TimeSeriesSchema("P", "m", List.of()));
        assertIae("at least one", () -> new TimeSeriesSchema("P", "m", null));
        assertIae("statistic name", () -> new TimeSeriesSchema("P", "m", Arrays.asList("a", null)));
        assertIae("statistic name", () -> new TimeSeriesSchema("P", "m", List.of("a", "")));
        assertIae("Duplicate statistic 'a'", () -> new TimeSeriesSchema("P", "m", List.of("a", "b", "a")));
        assertIae("must not also be a statistic", () -> new TimeSeriesSchema("P", "m", List.of("a", "m")));
    }

    private static void assertIae(String fragment, Runnable r) {
        var e = assertThrows(IllegalArgumentException.class, r::run);
        assertTrue(e.getMessage().contains(fragment), e.getMessage());
    }
}
