package io.github.timeseries.neo4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.neo4j.graphdb.Entity;

/**
 * {@link TimeSeriesStore} over native array properties. Reads validate only what they touch: the mask (presence,
 * type, and each element read) and the requested statistic (presence, type, length) - not every managed property.
 */
public final class Neo4jArrayTimeSeriesStore implements TimeSeriesStore {

    @Override
    public Series read(Entity entity, TimeSeriesSchema schema, String statistic) {
        requireStatistic(schema, statistic);
        return read(entity, schema, statistic, mask(entity, schema));
    }

    /** Like {@link #read(Entity, TimeSeriesSchema, String)} but reuses a mask already loaded and checked. */
    static Series read(Entity entity, TimeSeriesSchema schema, String statistic, Object mask) {
        requireStatistic(schema, statistic);
        Object values = entity.getProperty(statistic, null);
        String error = TimeSeriesValidator.statisticError(statistic, values, schema.maskProperty(),
                TimeSeriesArray.length(mask));
        if (error != null) throw corrupt(entity, error);
        return new Series(statistic, values, schema.maskProperty(), mask, entity.getElementId());
    }

    @Override
    public Number at(Entity entity, TimeSeriesSchema schema, String statistic, long gameIndex) {
        Series s = read(entity, schema, statistic);
        int i = index(gameIndex, s.length());
        return s.played(i) ? TimeSeriesArray.readNumeric(s.values(), i) : null;
    }

    @Override
    public boolean played(Entity entity, TimeSeriesSchema schema, long gameIndex) {
        Object mask = mask(entity, schema);
        var s = new Series(null, null, schema.maskProperty(), mask, entity.getElementId());
        return s.played(index(gameIndex, TimeSeriesArray.length(mask)));
    }

    @Override
    public Object series(Entity entity, TimeSeriesSchema schema, String statistic) {
        return read(entity, schema, statistic).values();
    }

    @Override
    public Object range(Entity entity, TimeSeriesSchema schema, String statistic, long start, long end) {
        Series s = read(entity, schema, statistic);
        checkRange(start, end, s.length());
        return TimeSeriesArray.copyRange(s.values(), (int) start, (int) end);
    }

    // ---------- writes: validate everything, build every replacement array, THEN setProperty ----------
    // ponytail: one element changed = whole primitive array copied and the property replaced (O(T) per write);
    // inherent to native array properties, measured in step 10.

    @Override
    public void initialize(Entity entity, TimeSeriesSchema schema, List<String> statistics, long length) {
        if (!schema.statistics().equals(statistics)) {
            throw new IllegalArgumentException("initialize statistics " + statistics + " must equal the statistics of "
                    + "schema '" + schema.label() + "' in the same order: " + schema.statistics());
        }
        if (length < 0) throw new IllegalArgumentException("Length must be non-negative, got " + length);
        if (length > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("Length " + length + " exceeds the maximum array length");
        }
        for (String p : statistics) requireAbsent(entity, p);
        requireAbsent(entity, schema.maskProperty());
        int n = (int) length; // explicit Java arrays: a Cypher [] would be stored as String[]
        for (String p : statistics) entity.setProperty(p, new long[n]);
        entity.setProperty(schema.maskProperty(), new boolean[n]);
    }

    @Override
    public void set(Entity entity, TimeSeriesSchema schema, String statistic, long gameIndex, Object value) {
        Series s = read(entity, schema, statistic);
        int i = index(gameIndex, s.length());
        entity.setProperty(statistic, withValue(s, i, value));
    }

    @Override
    public void setPlayed(Entity entity, TimeSeriesSchema schema, long gameIndex, boolean played) {
        Object mask = writableMask(entity, schema);
        int i = index(gameIndex, TimeSeriesArray.length(mask));
        entity.setProperty(schema.maskProperty(), TimeSeriesArray.copyAndSetMask(mask, i, played));
    }

    @Override
    public void setGame(Entity entity, TimeSeriesSchema schema, long gameIndex, Map<String, Object> values) {
        if (values == null) throw new IllegalArgumentException("Statistics map cannot be null");
        if (values.isEmpty()) throw new IllegalArgumentException("setGame requires at least one statistic");
        Object mask = writableMask(entity, schema);
        int i = index(gameIndex, TimeSeriesArray.length(mask));
        var replacements = new LinkedHashMap<String, Object>();
        for (var e : values.entrySet()) {
            if (e.getKey().equals(schema.maskProperty())) {
                throw new IllegalArgumentException("Mask property '" + schema.maskProperty()
                        + "' cannot be set through setGame; it is set to true automatically");
            }
            replacements.put(e.getKey(), withValue(read(entity, schema, e.getKey(), mask), i, e.getValue()));
        }
        Object newMask = TimeSeriesArray.copyAndSetMask(mask, i, true);
        replacements.forEach(entity::setProperty);
        entity.setProperty(schema.maskProperty(), newMask);
    }

    @Override
    public void extend(Entity entity, TimeSeriesSchema schema, long length) {
        if (length < 0) throw new IllegalArgumentException("Length must be non-negative, got " + length);
        if (length > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("Length " + length + " exceeds the maximum array length");
        }
        Object mask = writableMask(entity, schema);
        int current = TimeSeriesArray.length(mask);
        if (length < current) {
            throw new IllegalArgumentException("Cannot shrink time series of entity " + entity.getElementId()
                    + " from length " + current + " to " + length + "; extend never truncates");
        }
        var replacements = new LinkedHashMap<String, Object>();
        for (String stat : schema.statistics()) replacements.put(stat, read(entity, schema, stat, mask).values());
        if (length == current) return; // validated no-op
        replacements.replaceAll((stat, values) -> TimeSeriesArray.copyOfLength(values, (int) length));
        replacements.put(schema.maskProperty(), TimeSeriesArray.copyOfLength(mask, (int) length));
        replacements.forEach(entity::setProperty);
    }

    private static void requireStatistic(TimeSeriesSchema schema, String statistic) {
        if (!schema.statistics().contains(statistic)) {
            throw new IllegalArgumentException(
                    "Unknown time-series property '" + statistic + "' for schema '" + schema.label() + "'");
        }
    }

    private static Object withValue(Series s, int i, Object value) {
        if (value == null) throw new IllegalArgumentException("Value for '" + s.statistic() + "' cannot be null");
        try {
            return TimeSeriesArray.copyAndSet(s.values(), i, value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid value for '" + s.statistic() + "': " + e.getMessage());
        }
    }

    /** Mask that is about to be rewritten: every value must be valid, so corruption is never copied forward. */
    private static Object writableMask(Entity entity, TimeSeriesSchema schema) {
        Object mask = mask(entity, schema);
        int bad = TimeSeriesArray.invalidMaskIndex(mask);
        if (bad >= 0) {
            throw corrupt(entity, TimeSeriesValidator.invalidMaskValue(schema.maskProperty(),
                    TimeSeriesArray.integralAt(mask, bad), bad));
        }
        return mask;
    }

    private static void requireAbsent(Entity entity, String property) {
        if (entity.hasProperty(property)) {
            throw new IllegalStateException("Time-series property '" + property + "' already exists on entity "
                    + entity.getElementId() + "; initialize only creates new series");
        }
    }

    static int index(long gameIndex, int length) {
        if (gameIndex < 0) throw new IllegalArgumentException("Game index " + gameIndex + " must be non-negative");
        if (gameIndex >= length) {
            throw new IllegalArgumentException(
                    "Game index " + gameIndex + " is outside time-series length " + length);
        }
        return (int) gameIndex;
    }

    /** Half-open [start, end) must satisfy 0 <= start <= end <= length. Never clamps. */
    static void checkRange(long start, long end, int length) {
        if (start < 0) throw new IllegalArgumentException("Range start " + start + " must be non-negative");
        if (end < start) {
            throw new IllegalArgumentException("Invalid range [" + start + ", " + end + "): end is before start");
        }
        if (end > length) {
            throw new IllegalArgumentException(
                    "Range end " + end + " is outside time-series length " + length + " (range is [start, end))");
        }
    }

    /** The mask, checked for presence and type (values are checked per element when read). */
    static Object mask(Entity entity, TimeSeriesSchema schema) {
        Object mask = entity.getProperty(schema.maskProperty(), null);
        String error = TimeSeriesValidator.maskError(schema.maskProperty(), mask);
        if (error != null) throw corrupt(entity, error);
        return mask;
    }

    private static IllegalStateException corrupt(Entity entity, String message) {
        return new IllegalStateException(message + " (entity " + entity.getElementId() + ")");
    }
}
