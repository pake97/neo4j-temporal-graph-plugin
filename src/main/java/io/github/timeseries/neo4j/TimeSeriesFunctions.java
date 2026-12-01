package io.github.timeseries.neo4j;

import io.github.timeseries.neo4j.TimeSeriesStore.Series;
import org.neo4j.graphdb.Entity;
import org.neo4j.graphdb.Transaction;
import org.neo4j.procedure.Context;
import org.neo4j.procedure.Description;
import org.neo4j.procedure.Name;
import org.neo4j.procedure.UserFunction;

/** Read-only Cypher functions: argument checks, schema resolution, store call, return conversion. */
public class TimeSeriesFunctions {

    static final String VERSION =
            java.util.Objects.requireNonNullElse(TimeSeriesFunctions.class.getPackage().getImplementationVersion(), "dev");

    private static final TimeSeriesStore STORE = new Neo4jArrayTimeSeriesStore();

    @Context public Transaction tx;

    @UserFunction("timeseries.version")
    @Description("timeseries.version() :: STRING - plugin version; use to verify installation.")
    public String version() {
        return VERSION;
    }

    @UserFunction("timeseries.at")
    @Description("timeseries.at(entity, statistic, gameIndex) :: INTEGER | FLOAT - value at gameIndex, "
            + "null if the entity did not play that game.")
    public Number at(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("gameIndex") Long gameIndex) {
        Entity e = entity(entity);
        return STORE.at(e, schema(e), name(statistic), index(gameIndex, "Game index"));
    }

    @UserFunction("timeseries.played")
    @Description("timeseries.played(entity, gameIndex) :: BOOLEAN - the mask value at gameIndex.")
    public Boolean played(@Name("entity") Object entity, @Name("gameIndex") Long gameIndex) {
        Entity e = entity(entity);
        return STORE.played(e, schema(e), index(gameIndex, "Game index"));
    }

    @UserFunction("timeseries.series")
    @Description("timeseries.series(entity, statistic) :: LIST<INTEGER | FLOAT> - raw stored vector, mask NOT applied.")
    public Object series(@Name("entity") Object entity, @Name("statistic") String statistic) {
        Entity e = entity(entity);
        return TimeSeriesArray.toCypherList(STORE.series(e, schema(e), name(statistic)));
    }

    @UserFunction("timeseries.range")
    @Description("timeseries.range(entity, statistic, start, end) :: LIST<INTEGER | FLOAT> - raw values in the "
            + "half-open range [start, end), mask NOT applied.")
    public Object range(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("start") Long start, @Name("end") Long end) {
        Entity e = entity(entity);
        return TimeSeriesArray.toCypherList(
                STORE.range(e, schema(e), name(statistic), index(start, "Range start"), index(end, "Range end")));
    }

    // ---------- range aggregations over [start, end), played games only ----------

    @UserFunction("timeseries.count")
    @Description("timeseries.count(entity, statistic, start, end) :: INTEGER - number of played games in [start, end).")
    public Long count(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("start") Long start, @Name("end") Long end) {
        Series s = read(entity, statistic);
        checkRange(s, start, end);
        return TimeSeriesAggregator.count(s, start.intValue(), end.intValue());
    }

    @UserFunction("timeseries.sum")
    @Description("timeseries.sum(entity, statistic, start, end) :: INTEGER | FLOAT - sum over played games in "
            + "[start, end); 0 / 0.0 if none.")
    public Number sum(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("start") Long start, @Name("end") Long end) {
        Series s = read(entity, statistic);
        checkRange(s, start, end);
        return TimeSeriesAggregator.sum(s, start.intValue(), end.intValue());
    }

    @UserFunction("timeseries.avg")
    @Description("timeseries.avg(entity, statistic, start, end) :: FLOAT - mean over played games in [start, end); "
            + "null if none.")
    public Double avg(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("start") Long start, @Name("end") Long end) {
        Series s = read(entity, statistic);
        checkRange(s, start, end);
        return TimeSeriesAggregator.avg(s, start.intValue(), end.intValue());
    }

    @UserFunction("timeseries.min")
    @Description("timeseries.min(entity, statistic, start, end) :: INTEGER | FLOAT - minimum over played games in "
            + "[start, end); null if none.")
    public Number min(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("start") Long start, @Name("end") Long end) {
        Series s = read(entity, statistic);
        checkRange(s, start, end);
        return TimeSeriesAggregator.min(s, start.intValue(), end.intValue());
    }

    @UserFunction("timeseries.max")
    @Description("timeseries.max(entity, statistic, start, end) :: INTEGER | FLOAT - maximum over played games in "
            + "[start, end); null if none.")
    public Number max(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("start") Long start, @Name("end") Long end) {
        Series s = read(entity, statistic);
        checkRange(s, start, end);
        return TimeSeriesAggregator.max(s, start.intValue(), end.intValue());
    }

    @UserFunction("timeseries.stddev")
    @Description("timeseries.stddev(entity, statistic, start, end) :: FLOAT - POPULATION standard deviation over "
            + "played games in [start, end); null if none, 0.0 for one.")
    public Double stddev(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("start") Long start, @Name("end") Long end) {
        Series s = read(entity, statistic);
        checkRange(s, start, end);
        return TimeSeriesAggregator.stddev(s, start.intValue(), end.intValue());
    }

    // ---------- last n played games ----------

    @UserFunction("timeseries.lastN")
    @Description("timeseries.lastN(entity, statistic, n) :: LIST<INTEGER | FLOAT> - values of the last n PLAYED "
            + "games, oldest first; fewer if fewer were played.")
    public Object lastN(@Name("entity") Object entity, @Name("statistic") String statistic, @Name("n") Long n) {
        return TimeSeriesAggregator.lastN(read(entity, statistic), n(n));
    }

    @UserFunction("timeseries.avgLastN")
    @Description("timeseries.avgLastN(entity, statistic, n) :: FLOAT - mean of the last n played games; null if none.")
    public Double avgLastN(@Name("entity") Object entity, @Name("statistic") String statistic, @Name("n") Long n) {
        return TimeSeriesAggregator.avgLastN(read(entity, statistic), n(n));
    }

    @UserFunction("timeseries.sumLastN")
    @Description("timeseries.sumLastN(entity, statistic, n) :: INTEGER | FLOAT - sum of the last n played games; "
            + "0 / 0.0 if none.")
    public Number sumLastN(@Name("entity") Object entity, @Name("statistic") String statistic, @Name("n") Long n) {
        return TimeSeriesAggregator.sumLastN(read(entity, statistic), n(n));
    }

    // ---------- global game coordinates ----------

    @UserFunction("timeseries.gameIndex")
    @Description("timeseries.gameIndex(gameId) :: INTEGER - gameIndex of the Game with this gameId; null if none.")
    public Long gameIndex(@Name("gameId") String gameId) {
        if (gameId == null) throw new IllegalArgumentException("Game id cannot be null");
        var idx = GameIndexResolver.getIndex(tx, gameId);
        return idx.isPresent() ? idx.getAsLong() : null;
    }

    @UserFunction("timeseries.gameId")
    @Description("timeseries.gameId(gameIndex) :: STRING - gameId of the Game at this gameIndex; null if none.")
    public String gameId(@Name("gameIndex") Long gameIndex) {
        return GameIndexResolver.getGameId(tx, index(gameIndex, "Game index")).orElse(null);
    }

    @UserFunction("timeseries.gameCount")
    @Description("timeseries.gameCount() :: INTEGER - number of games G (indices 0..G-1); validates the Game index, "
            + "O(number of games).")
    public Long gameCount() {
        return GameIndexResolver.gameCount(tx);
    }

    // ---------- helpers ----------

    private Series read(Object entity, String statistic) {
        Entity e = entity(entity);
        return STORE.read(e, schema(e), name(statistic));
    }

    private static void checkRange(Series s, Long start, Long end) {
        Neo4jArrayTimeSeriesStore.checkRange(index(start, "Range start"), index(end, "Range end"), s.length());
    }

    private static long n(Long n) {
        return index(n, "n");
    }

    private TimeSeriesSchema schema(Entity e) {
        return TimeSeriesSchemaRegistry.resolve(tx, e);
    }

    static Entity entity(Object value) {
        if (value == null) throw new IllegalArgumentException("Entity cannot be null");
        if (value instanceof Entity e) return e;
        throw new IllegalArgumentException("Expected a node or relationship but got " + TimeSeriesArray.typeName(value));
    }

    static String name(String statistic) {
        if (statistic == null || statistic.isEmpty()) {
            throw new IllegalArgumentException("Property name cannot be null or empty");
        }
        return statistic;
    }

    static long index(Long value, String what) {
        if (value == null) throw new IllegalArgumentException(what + " cannot be null");
        return value;
    }
}
