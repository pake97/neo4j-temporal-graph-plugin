package io.github.timeseries.neo4j;

import java.util.List;
import java.util.Map;
import org.neo4j.graphdb.Entity;

/**
 * Access to the time series of one entity under its resolved schema. Index arguments are application game indices.
 * Bad arguments throw IllegalArgumentException; corrupted data throws IllegalStateException.
 */
public interface TimeSeriesStore {

    /**
     * One statistic vector and the mask, already checked for presence, type and equal length. Mask values are
     * checked lazily, per element, by {@link #played(int)}.
     */
    record Series(String statistic, Object values, String maskProperty, Object mask, String elementId) {

        public int length() {
            return TimeSeriesArray.length(values);
        }

        /** Mask at {@code i}; an integer mask value other than 0/1 is reported with full context. */
        public boolean played(int i) {
            try {
                return TimeSeriesArray.readMask(mask, i);
            } catch (IllegalStateException e) {
                throw new IllegalStateException(
                        "Mask '" + maskProperty + "' has " + e.getMessage() + " (entity " + elementId + ")");
            }
        }
    }

    // ---- writes. Callers must hold the entity's write lock BEFORE calling (read-modify-write). ----

    /** Creates all schema statistics as long[length] zeros and the mask as boolean[length] false. */
    void initialize(Entity entity, TimeSeriesSchema schema, List<String> statistics, long length);

    /** Replaces one statistic value; the mask is not touched. */
    void set(Entity entity, TimeSeriesSchema schema, String statistic, long gameIndex, Object value);

    /** Replaces one mask value, preserving the mask's representation. */
    void setPlayed(Entity entity, TimeSeriesSchema schema, long gameIndex, boolean played);

    /** Replaces the supplied statistic values (partial maps allowed) and marks the game played. All or nothing. */
    void setGame(Entity entity, TimeSeriesSchema schema, long gameIndex, Map<String, Object> values);

    /**
     * Grows every managed statistic and the mask to {@code length}, keeping existing values and primitive types;
     * new positions are 0 / 0.0 / false. Equal length is a no-op; shorter is rejected (never truncates).
     */
    void extend(Entity entity, TimeSeriesSchema schema, long length);

    // ---- reads ----

    /** Checked statistic + mask for aggregation. */
    Series read(Entity entity, TimeSeriesSchema schema, String statistic);

    /** Value at {@code gameIndex}, or null if the mask says the entity did not play. Long or Double. */
    Number at(Entity entity, TimeSeriesSchema schema, String statistic, long gameIndex);

    boolean played(Entity entity, TimeSeriesSchema schema, long gameIndex);

    /** Raw stored vector (mask not applied), as the stored primitive array. */
    Object series(Entity entity, TimeSeriesSchema schema, String statistic);

    /** Raw stored values in [start, end) (mask not applied), as a primitive array of the stored type. */
    Object range(Entity entity, TimeSeriesSchema schema, String statistic, long start, long end);
}
