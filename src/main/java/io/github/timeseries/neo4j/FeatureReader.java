package io.github.timeseries.neo4j;

import io.github.timeseries.neo4j.TimeSeriesStore.Series;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;

/**
 * ML feature extraction for every node carrying a managed label: {@link #snapshot} (one game, X_t [N, F]) and
 * {@link #window} (games [start, end), X [N, T, F] flattened per node). Everything independent of the node
 * (schema, requested statistics, game range) is validated once up front; nodes are then streamed lazily from a label
 * scan, one row at a time. Values are raw stored values; validity is the separate mask.
 */
final class FeatureReader {

    record SnapshotRow(String elementId, List<Number> values, boolean played) {}

    /** values is game-major: values[t * F + f] = statistic f at game start + t. */
    record WindowRow(String elementId, List<Number> values, List<Boolean> mask) {}

    private FeatureReader() {}

    static Stream<SnapshotRow> snapshot(Transaction tx, String label, long gameIndex, List<String> statistics) {
        TimeSeriesSchema schema = schemaFor(tx, label);
        checkStatistics(schema, statistics);
        if (gameIndex < 0) throw new IllegalArgumentException("Game index " + gameIndex + " must be non-negative");
        long games = gameCount(tx);
        if (gameIndex >= games) {
            throw new IllegalArgumentException("Game index " + gameIndex + " does not exist: gameCount is " + games
                    + describeRange(games));
        }
        int t = (int) gameIndex;
        return scan(tx, label).map(n -> {
            Loaded l = load(n, schema, statistics, t + 1, "snapshot requires game index " + t);
            Number[] values = new Number[l.arrays.length];
            for (int f = 0; f < values.length; f++) values[f] = TimeSeriesArray.readNumeric(l.arrays[f], t);
            return new SnapshotRow(n.getElementId(), Arrays.asList(values), l.mask.played(t));
        });
    }

    static Stream<WindowRow> window(Transaction tx, String label, long start, long end, List<String> statistics) {
        TimeSeriesSchema schema = schemaFor(tx, label);
        checkStatistics(schema, statistics);
        if (start < 0) throw new IllegalArgumentException("Window start " + start + " must be non-negative");
        if (end < start) {
            throw new IllegalArgumentException("Invalid window [" + start + ", " + end + "): end is before start");
        }
        long games = gameCount(tx);
        if (end > games) { // also bounds an empty window: [G, G) is valid, [G+1, G+1) is not
            throw new IllegalArgumentException("Window end " + end + " exceeds gameCount " + games
                    + describeRange(games) + "; the window is [start, end)");
        }
        int from = (int) start, to = (int) end, features = statistics.size();
        return scan(tx, label).map(n -> {
            Loaded l = load(n, schema, statistics, to, "window requires end index " + to);
            Number[] values = new Number[(to - from) * features];
            Boolean[] mask = new Boolean[to - from];
            int k = 0;
            for (int t = from; t < to; t++) { // game-major: all F features of game t, then game t + 1
                mask[t - from] = l.mask.played(t);
                for (Object array : l.arrays) values[k++] = TimeSeriesArray.readNumeric(array, t);
            }
            return new WindowRow(n.getElementId(), Arrays.asList(values), Arrays.asList(mask));
        });
    }

    // ---------- shared, once per call ----------

    /** The schema registered for exactly this label; other labels on the nodes play no role. */
    static TimeSeriesSchema schemaFor(Transaction tx, String label) {
        if (label == null || label.isEmpty()) throw new IllegalArgumentException("Label cannot be null or empty");
        return TimeSeriesSchemaRegistry.get(tx, label).orElseThrow(() ->
                new IllegalArgumentException("No time-series schema registered for label '" + label + "'"));
    }

    /** Non-empty, no nulls/blanks, no duplicates, all registered. Request order is kept as the feature order. */
    static void checkStatistics(TimeSeriesSchema schema, List<String> statistics) {
        if (statistics == null) throw new IllegalArgumentException("Statistics list cannot be null");
        if (statistics.isEmpty()) throw new IllegalArgumentException("Statistics list must not be empty");
        var seen = new HashSet<String>();
        for (String s : statistics) {
            if (s == null || s.isEmpty()) throw new IllegalArgumentException("Property name cannot be null or empty");
            if (!schema.statistics().contains(s)) {
                throw new IllegalArgumentException(
                        "Unknown time-series property '" + s + "' for schema '" + schema.label() + "'");
            }
            if (!seen.add(s)) throw new IllegalArgumentException("Duplicate statistic '" + s + "' in request");
        }
    }

    /** Requires game setup and a valid, contiguous Game index (reuses timeseries.gameCount validation). */
    private static long gameCount(Transaction tx) {
        GameIndexResolver.requireSetup(tx);
        return GameIndexResolver.gameCount(tx);
    }

    private static String describeRange(long games) {
        return games == 0 ? " (no games registered)" : " (valid indices 0.." + (games - 1) + ")";
    }

    /** Lazy label scan; ResourceIterator.stream() closes the scan when Neo4j closes the stream (also on LIMIT). */
    private static Stream<Node> scan(Transaction tx, String label) {
        return tx.findNodes(Label.label(label)).stream();
    }

    // ---------- shared, once per node ----------

    private record Loaded(Series mask, Object[] arrays) {}

    /**
     * Mask read and checked once, its length required to be at least {@code requiredLength}; each requested
     * statistic read once (whole primitive array, as Neo4j stores it) and checked against the mask. Unrequested
     * statistics are never read.
     */
    private static Loaded load(Node n, TimeSeriesSchema schema, List<String> statistics, int requiredLength,
            String requirement) {
        Object mask = Neo4jArrayTimeSeriesStore.mask(n, schema);
        int length = TimeSeriesArray.length(mask);
        if (length < requiredLength) {
            throw new IllegalStateException("Entity '" + n.getElementId() + "' has time-series length " + length
                    + " but " + requirement + "; extend it first (timeseries.extend / timeseries.extendCurrent)");
        }
        Object[] arrays = new Object[statistics.size()];
        for (int f = 0; f < arrays.length; f++) {
            arrays[f] = Neo4jArrayTimeSeriesStore.read(n, schema, statistics.get(f), mask).values();
        }
        return new Loaded(new Series(null, null, schema.maskProperty(), mask, n.getElementId()), arrays);
    }
}
