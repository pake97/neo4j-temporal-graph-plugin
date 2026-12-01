package io.github.timeseries.neo4j;

import java.util.HashSet;
import java.util.List;

/**
 * Immutable time-series schema for one label. Statistics keep caller order: that order is the feature axis (F)
 * used by snapshot/window extraction.
 */
public record TimeSeriesSchema(String label, String maskProperty, List<String> statistics) {

    public TimeSeriesSchema {
        requireName(label, "label");
        requireName(maskProperty, "maskProperty");
        if (statistics == null || statistics.isEmpty()) {
            throw new IllegalArgumentException("statistics must contain at least one property name");
        }
        var seen = new HashSet<String>();
        for (String s : statistics) {
            requireName(s, "statistic name");
            if (!seen.add(s)) throw new IllegalArgumentException("Duplicate statistic '" + s + "'");
        }
        if (seen.contains(maskProperty)) {
            throw new IllegalArgumentException("Mask property '" + maskProperty + "' must not also be a statistic");
        }
        statistics = List.copyOf(statistics);
    }

    private static void requireName(String value, String what) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(what + " must be a non-empty string");
    }
}
