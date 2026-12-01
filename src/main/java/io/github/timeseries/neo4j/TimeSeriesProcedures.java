package io.github.timeseries.neo4j;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.neo4j.graphdb.Entity;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;
import org.neo4j.procedure.Context;
import org.neo4j.procedure.Description;
import org.neo4j.procedure.Mode;
import org.neo4j.procedure.Name;
import org.neo4j.procedure.Procedure;

/** Thin Cypher procedure layer. */
public class TimeSeriesProcedures {

    @Context public Transaction tx;
    @Context public GraphDatabaseService db;

    public static class SchemaRow {
        public String label;
        public String maskProperty;
        public List<String> statistics;

        SchemaRow(TimeSeriesSchema s) {
            label = s.label();
            maskProperty = s.maskProperty();
            statistics = s.statistics();
        }
    }

    public static class DropRow {
        public String label;
        public boolean dropped;

        DropRow(String label, boolean dropped) {
            this.label = label;
            this.dropped = dropped;
        }
    }

    public static class ValidationRow {
        public boolean valid;
        public List<String> errors;

        ValidationRow(TimeSeriesValidator.ValidationResult r) {
            valid = r.valid();
            errors = r.errors();
        }
    }

    public static class LabelValidationRow {
        public String elementId;
        public boolean valid;
        public List<String> errors;

        LabelValidationRow(String elementId, TimeSeriesValidator.ValidationResult r) {
            this.elementId = elementId;
            valid = r.valid();
            errors = r.errors();
        }
    }

    public static class WriteRow {
        public String elementId;

        WriteRow(Entity e) {
            elementId = e.getElementId();
        }
    }

    private static final TimeSeriesStore STORE = new Neo4jArrayTimeSeriesStore();

    @Procedure(name = "timeseries.schema.create", mode = Mode.SCHEMA)
    @Description("timeseries.schema.create(label, maskProperty, statistics) - register a time-series schema. "
            + "Idempotent for an identical definition; errors if a different one exists.")
    public Stream<SchemaRow> schemaCreate(@Name("label") String label, @Name("maskProperty") String maskProperty,
            @Name("statistics") List<String> statistics) {
        new TimeSeriesSchema(label, maskProperty, statistics); // validate args before touching the schema
        TimeSeriesSchemaRegistry.ensureConstraint(db);
        return Stream.of(new SchemaRow(TimeSeriesSchemaRegistry.create(tx, label, maskProperty, statistics)));
    }

    @Procedure(name = "timeseries.schema.get", mode = Mode.READ)
    @Description("timeseries.schema.get(label = '') - the schema for a label (zero rows if none); "
            + "no argument lists all schemas.")
    public Stream<SchemaRow> schemaGet(@Name(value = "label", defaultValue = "") String label) {
        if (label == null || label.isEmpty()) return TimeSeriesSchemaRegistry.all(tx).map(SchemaRow::new);
        return TimeSeriesSchemaRegistry.get(tx, label).stream().map(SchemaRow::new);
    }

    @Procedure(name = "timeseries.schema.drop", mode = Mode.WRITE)
    @Description("timeseries.schema.drop(label) - delete only the schema metadata; data is untouched. Idempotent.")
    public Stream<DropRow> schemaDrop(@Name("label") String label) {
        return Stream.of(new DropRow(label, TimeSeriesSchemaRegistry.drop(tx, label)));
    }

    @Procedure(name = "timeseries.validate", mode = Mode.READ)
    @Description("timeseries.validate(node) - check a node against its registered time-series schema.")
    public Stream<ValidationRow> validate(@Name("node") Node node) {
        return Stream.of(new ValidationRow(
                TimeSeriesValidator.validate(node, l -> TimeSeriesSchemaRegistry.get(tx, l))));
    }

    @Procedure(name = "timeseries.validateLabel", mode = Mode.READ)
    @Description("timeseries.validateLabel(label) - stream one validation row per node carrying the label.")
    public Stream<LabelValidationRow> validateLabel(@Name("label") String label) {
        if (TimeSeriesSchemaRegistry.get(tx, label).isEmpty()) {
            throw new IllegalArgumentException("No time-series schema registered for label '" + label + "'");
        }
        Map<String, TimeSeriesSchema> schemas = TimeSeriesSchemaRegistry.all(tx)
                .collect(Collectors.toMap(TimeSeriesSchema::label, s -> s));
        return tx.findNodes(Label.label(label)).stream().map(n -> new LabelValidationRow(n.getElementId(),
                TimeSeriesValidator.validate(n, l -> Optional.ofNullable(schemas.get(l)))));
    }

    // ---------- writes ----------

    @Procedure(name = "timeseries.initialize", mode = Mode.WRITE)
    @Description("timeseries.initialize(entity, statistics, length) - create the schema's statistics as long[length] "
            + "zeros and the mask as boolean[length] false. statistics must equal the schema's, in order. "
            + "Fails if any series already exists.")
    public Stream<WriteRow> initialize(@Name("entity") Object entity, @Name("statistics") List<String> statistics,
            @Name("length") Long length) {
        if (statistics == null) throw new IllegalArgumentException("Statistics list cannot be null");
        long n = TimeSeriesFunctions.index(length, "Length");
        Entity e = lockedEntity(entity);
        STORE.initialize(e, schema(e), statistics, n);
        return Stream.of(new WriteRow(e));
    }

    @Procedure(name = "timeseries.initializeCurrent", mode = Mode.WRITE)
    @Description("timeseries.initializeCurrent(entity, statistics) - timeseries.initialize with length = "
            + "timeseries.gameCount().")
    public Stream<WriteRow> initializeCurrent(@Name("entity") Object entity,
            @Name("statistics") List<String> statistics) {
        return initialize(entity, statistics, GameIndexResolver.gameCount(tx));
    }

    @Procedure(name = "timeseries.extend", mode = Mode.WRITE)
    @Description("timeseries.extend(entity, length) - grow every managed array to length (0/0.0/false padding, "
            + "types preserved). Equal length is a no-op; shorter is rejected.")
    public Stream<WriteRow> extend(@Name("entity") Object entity, @Name("length") Long length) {
        long n = TimeSeriesFunctions.index(length, "Length");
        Entity e = lockedEntity(entity);
        STORE.extend(e, schema(e), n);
        return Stream.of(new WriteRow(e));
    }

    @Procedure(name = "timeseries.extendCurrent", mode = Mode.WRITE)
    @Description("timeseries.extendCurrent(entity) - timeseries.extend to timeseries.gameCount(). For many entities "
            + "prefer WITH timeseries.gameCount() AS g ... CALL timeseries.extend(p, g).")
    public Stream<WriteRow> extendCurrent(@Name("entity") Object entity) {
        return extend(entity, GameIndexResolver.gameCount(tx));
    }

    // ---------- extraction ----------

    public static class SnapshotRow {
        public String elementId;
        public List<Number> values;
        public boolean played;

        SnapshotRow(FeatureReader.SnapshotRow r) {
            elementId = r.elementId();
            values = r.values();
            played = r.played();
        }
    }

    @Procedure(name = "timeseries.snapshot", mode = Mode.READ)
    @Description("timeseries.snapshot(label, gameIndex, statistics) - one row per node with the label: raw values of "
            + "the requested statistics at gameIndex (in request order) and the played flag. Row order unspecified.")
    public Stream<SnapshotRow> snapshot(@Name("label") String label, @Name("gameIndex") Long gameIndex,
            @Name("statistics") List<String> statistics) {
        long t = TimeSeriesFunctions.index(gameIndex, "Game index");
        return FeatureReader.snapshot(tx, label, t, statistics).map(SnapshotRow::new);
    }

    public static class WindowRow {
        public String elementId;
        public List<Number> values;
        public List<Boolean> mask;

        WindowRow(FeatureReader.WindowRow r) {
            elementId = r.elementId();
            values = r.values();
            mask = r.mask();
        }
    }

    @Procedure(name = "timeseries.window", mode = Mode.READ)
    @Description("timeseries.window(label, start, end, statistics) - one row per node with the label: raw values of "
            + "games [start, end) as a flat game-major list (values[t*F + f]) and the mask (length T). "
            + "Row order unspecified.")
    public Stream<WindowRow> window(@Name("label") String label, @Name("start") Long start, @Name("end") Long end,
            @Name("statistics") List<String> statistics) {
        long from = TimeSeriesFunctions.index(start, "Window start");
        long to = TimeSeriesFunctions.index(end, "Window end");
        return FeatureReader.window(tx, label, from, to, statistics).map(WindowRow::new);
    }

    // ---------- games ----------

    public static class GameRow {
        public String gameId;
        public long gameIndex;

        GameRow(GameIndexResolver.Registration r) {
            gameId = r.gameId();
            gameIndex = r.gameIndex();
        }
    }

    public static class ConstraintRow {
        public String constraint;

        ConstraintRow(String name) {
            constraint = name;
        }
    }

    @Procedure(name = "timeseries.game.setup", mode = Mode.SCHEMA)
    @Description("timeseries.game.setup() - once, idempotent: uniqueness constraints on Game.gameId and "
            + "Game.gameIndex plus the index-assignment lock. Requires schema privileges.")
    public Stream<ConstraintRow> gameSetup() {
        return GameIndexResolver.setup(tx, db).stream().map(ConstraintRow::new);
    }

    @Procedure(name = "timeseries.game.register", mode = Mode.WRITE)
    @Description("timeseries.game.register(gameId) - create (:Game {gameId, gameIndex: next index}) or return the "
            + "existing one. Idempotent; concurrency-safe; never touches players. Needs timeseries.game.setup() once.")
    public Stream<GameRow> gameRegister(@Name("gameId") String gameId) {
        if (gameId == null || gameId.isEmpty()) throw new IllegalArgumentException("Game id cannot be null or empty");
        return Stream.of(new GameRow(GameIndexResolver.register(tx, gameId)));
    }

    @Procedure(name = "timeseries.game.validate", mode = Mode.READ)
    @Description("timeseries.game.validate() - check every Game has a unique string gameId and a unique integer "
            + "gameIndex, contiguous 0..G-1.")
    public Stream<ValidationRow> gameValidate() {
        var errors = GameIndexResolver.validate(tx);
        return Stream.of(new ValidationRow(new TimeSeriesValidator.ValidationResult(errors.isEmpty(), errors)));
    }

    @Procedure(name = "timeseries.set", mode = Mode.WRITE)
    @Description("timeseries.set(entity, statistic, gameIndex, value) - replace one statistic value. "
            + "Does NOT change the mask.")
    public Stream<WriteRow> set(@Name("entity") Object entity, @Name("statistic") String statistic,
            @Name("gameIndex") Long gameIndex, @Name("value") Object value) {
        String stat = TimeSeriesFunctions.name(statistic);
        long i = TimeSeriesFunctions.index(gameIndex, "Game index");
        if (value == null) throw new IllegalArgumentException("Value cannot be null");
        Entity e = lockedEntity(entity);
        STORE.set(e, schema(e), stat, i, value);
        return Stream.of(new WriteRow(e));
    }

    @Procedure(name = "timeseries.setPlayed", mode = Mode.WRITE)
    @Description("timeseries.setPlayed(entity, gameIndex, played) - set one mask value; statistics untouched.")
    public Stream<WriteRow> setPlayed(@Name("entity") Object entity, @Name("gameIndex") Long gameIndex,
            @Name("played") Boolean played) {
        long i = TimeSeriesFunctions.index(gameIndex, "Game index");
        if (played == null) throw new IllegalArgumentException("played cannot be null");
        Entity e = lockedEntity(entity);
        STORE.setPlayed(e, schema(e), i, played);
        return Stream.of(new WriteRow(e));
    }

    @Procedure(name = "timeseries.setGame", mode = Mode.WRITE)
    @Description("timeseries.setGame(entity, gameIndex, values) - replace the given statistics (partial map allowed) "
            + "and mark the game played, atomically. Re-running corrects a game.")
    public Stream<WriteRow> setGame(@Name("entity") Object entity, @Name("gameIndex") Long gameIndex,
            @Name("values") Map<String, Object> values) {
        long i = TimeSeriesFunctions.index(gameIndex, "Game index");
        if (values == null) throw new IllegalArgumentException("Statistics map cannot be null");
        Entity e = lockedEntity(entity);
        STORE.setGame(e, schema(e), i, values);
        return Stream.of(new WriteRow(e));
    }

    @Procedure(name = "timeseries.clearGame", mode = Mode.WRITE)
    @Description("timeseries.clearGame(entity, gameIndex) - mark the game not played; statistic values are kept.")
    public Stream<WriteRow> clearGame(@Name("entity") Object entity, @Name("gameIndex") Long gameIndex) {
        long i = TimeSeriesFunctions.index(gameIndex, "Game index");
        Entity e = lockedEntity(entity);
        STORE.setPlayed(e, schema(e), i, false);
        return Stream.of(new WriteRow(e));
    }

    /**
     * Every write goes through here: the entity's exclusive lock is taken BEFORE any managed array is read, so
     * concurrent read-modify-writes on the same entity serialize instead of losing updates. Held until commit.
     */
    private Entity lockedEntity(Object entity) {
        Entity e = TimeSeriesFunctions.entity(entity);
        tx.acquireWriteLock(e);
        return e;
    }

    private TimeSeriesSchema schema(Entity e) {
        return TimeSeriesSchemaRegistry.resolve(tx, e);
    }
}
