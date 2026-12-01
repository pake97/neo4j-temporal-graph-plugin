package io.github.timeseries.neo4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeSet;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;
import org.neo4j.graphdb.schema.ConstraintDefinition;
import org.neo4j.graphdb.schema.ConstraintType;

/**
 * Sole owner of the global game coordinate system: {@code (:Game {gameId, gameIndex})}, where array position i of
 * every time series means the Game with gameIndex = i. Indices must be contiguous 0..G-1.
 */
public final class GameIndexResolver {

    static final Label GAME = Label.label("Game");
    /** Singleton used only as a mutex for index assignment. */
    static final Label LOCK = Label.label("_TimeSeriesGameIndex");

    public record Registration(String gameId, long gameIndex) {}

    /** One Game node as stored; values may be of any type (or null) when the data is malformed. */
    record GameRecord(String elementId, Object gameId, Object gameIndex) {}

    private GameIndexResolver() {}

    public static OptionalLong getIndex(Transaction tx, String gameId) {
        Node g = tx.findNode(GAME, "gameId", gameId);
        if (g == null) return OptionalLong.empty();
        Object idx = g.getProperty("gameIndex", null);
        if (!(idx instanceof Long l) || l < 0) {
            throw new IllegalStateException("Game '" + gameId + "' has invalid gameIndex " + describe(idx)
                    + " (see timeseries.game.validate)");
        }
        return OptionalLong.of(l);
    }

    public static Optional<String> getGameId(Transaction tx, long gameIndex) {
        if (gameIndex < 0) throw new IllegalArgumentException("Game index " + gameIndex + " must be non-negative");
        Node g = tx.findNode(GAME, "gameIndex", gameIndex);
        if (g == null) return Optional.empty();
        Object id = g.getProperty("gameId", null);
        if (!(id instanceof String s)) {
            throw new IllegalStateException("Game with gameIndex " + gameIndex + " has invalid gameId " + describe(id)
                    + " (see timeseries.game.validate)");
        }
        return Optional.of(s);
    }

    /**
     * G = number of games = max(gameIndex) + 1. Validates the whole index first (one pass over all Game nodes) so a
     * gap or malformed Game can never produce a wrong vector length.
     */
    public static long gameCount(Transaction tx) {
        List<String> errors = validate(tx);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("Game index is invalid: " + errors.get(0)
                    + (errors.size() > 1 ? " (and " + (errors.size() - 1) + " more)" : "")
                    + "; see timeseries.game.validate");
        }
        try (var games = tx.findNodes(GAME)) {
            return games.stream().count();
        }
    }

    public static List<String> validate(Transaction tx) {
        try (var games = tx.findNodes(GAME)) {
            return validate(games.stream()
                    .map(n -> new GameRecord(n.getElementId(), n.getProperty("gameId", null),
                            n.getProperty("gameIndex", null)))
                    .toList());
        }
    }

    /** Pure validation: types, uniqueness, and contiguity 0..G-1. */
    static List<String> validate(List<GameRecord> games) {
        var errors = new ArrayList<String>();
        Map<Object, String> ids = new HashMap<>();
        Map<Long, String> indices = new HashMap<>();
        for (GameRecord g : games) {
            if (g.gameId() == null) errors.add("Game " + g.elementId() + " is missing gameId");
            else if (!(g.gameId() instanceof String)) {
                errors.add("Game " + g.elementId() + " has non-string gameId " + describe(g.gameId()));
            } else {
                String other = ids.putIfAbsent(g.gameId(), g.elementId());
                if (other != null) errors.add("Duplicate gameId '" + g.gameId() + "' on games " + other + ", " + g.elementId());
            }
            if (g.gameIndex() == null) errors.add("Game " + g.elementId() + " is missing gameIndex");
            else if (!(g.gameIndex() instanceof Long idx)) {
                errors.add("Game " + g.elementId() + " has non-integer gameIndex " + describe(g.gameIndex()));
            } else if (idx < 0) {
                errors.add("Game " + g.elementId() + " has negative gameIndex " + idx);
            } else {
                String other = indices.putIfAbsent(idx, g.elementId());
                if (other != null) errors.add("Duplicate gameIndex " + idx + " on games " + other + ", " + g.elementId());
            }
        }
        if (!indices.isEmpty()) {
            var sorted = new TreeSet<>(indices.keySet());
            long expected = 0;
            for (long idx : sorted) {
                if (idx != expected) {
                    long missing = sorted.last() + 1 - sorted.size();
                    errors.add("Game indices are not contiguous: gameIndex " + expected + " is missing (" + missing
                            + " missing in 0.." + sorted.last() + ")");
                    break;
                }
                expected++;
            }
        }
        return errors;
    }

    /**
     * One-time, idempotent setup (caller must run in Mode.SCHEMA): the uniqueness constraints on Game.gameId,
     * Game.gameIndex and the lock node, then the singleton lock node itself. Kept out of {@link #register} because
     * creating constraints lazily while other registrations run deadlocks on the Game label's schema lock.
     */
    public static List<String> setup(Transaction tx, GraphDatabaseService db) {
        ensureConstraints(db);
        tx.execute("MERGE (:_TimeSeriesGameIndex {key: 'global'})").close();
        return List.copyOf(new java.util.TreeSet<>(CONSTRAINTS.keySet()));
    }

    /**
     * Idempotent by gameId. New games get max(gameIndex) + 1, computed under an exclusive lock on the singleton
     * {@code (:_TimeSeriesGameIndex)} node, so concurrent registrations serialize and never share an index.
     * Never touches Player (or any time-series) nodes.
     */
    public static Registration register(Transaction tx, String gameId) {
        OptionalLong existing = getIndex(tx, gameId);
        if (existing.isPresent()) return new Registration(gameId, existing.getAsLong());

        tx.acquireWriteLock(requireSetup(tx));
        existing = getIndex(tx, gameId); // re-check: a concurrent registration may have committed meanwhile
        if (existing.isPresent()) return new Registration(gameId, existing.getAsLong());

        Object max = tx.execute("MATCH (g:Game) WHERE g.gameIndex IS :: INTEGER NOT NULL RETURN max(g.gameIndex) AS m")
                .next().get("m");
        long next = max == null ? 0 : (Long) max + 1;
        Node g = tx.createNode(GAME);
        g.setProperty("gameId", gameId);
        g.setProperty("gameIndex", next);
        return new Registration(gameId, next);
    }

    /** The lock node created by {@link #setup}; its absence means setup was never run. */
    static Node requireSetup(Transaction tx) {
        Node lock = tx.findNode(LOCK, "key", "global");
        if (lock == null) {
            throw new IllegalStateException(
                    "Game index is not set up: run CALL timeseries.game.setup() once (requires schema privileges)");
        }
        return lock;
    }

    static final Map<String, String[]> CONSTRAINTS = Map.of(
            "timeseries_game_id", new String[] {"Game", "gameId"},
            "timeseries_game_index", new String[] {"Game", "gameIndex"},
            "timeseries_game_index_lock", new String[] {"_TimeSeriesGameIndex", "key"});

    /**
     * Creates each missing uniqueness constraint. An equivalent existing constraint under any name counts, so
     * nothing is duplicated. Both the check and the creation run in a separate short transaction: schema and data
     * writes cannot share one, and reading the schema in the caller's transaction would hold a shared schema lock
     * on the label that the creating transaction (same thread) then waits for forever.
     */
    static void ensureConstraints(GraphDatabaseService db) {
        CONSTRAINTS.forEach((name, target) -> {
            try (Transaction schemaTx = db.beginTx()) {
                if (hasUnique(schemaTx, target[0], target[1])) return;
                schemaTx.execute("CREATE CONSTRAINT " + name + " IF NOT EXISTS FOR (n:`" + target[0] + "`) REQUIRE n.`"
                        + target[1] + "` IS UNIQUE");
                schemaTx.commit();
            } catch (RuntimeException e) {
                try (Transaction check = db.beginTx()) { // lost a creation race: fine if it now exists
                    if (!hasUnique(check, target[0], target[1])) throw e;
                }
            }
        });
    }

    private static boolean hasUnique(Transaction tx, String label, String property) {
        for (ConstraintDefinition c : tx.schema().getConstraints(Label.label(label))) {
            if (!c.isConstraintType(ConstraintType.UNIQUENESS) && !c.isConstraintType(ConstraintType.NODE_KEY)) continue;
            var keys = new ArrayList<String>();
            c.getPropertyKeys().forEach(keys::add);
            if (keys.equals(List.of(property))) return true;
        }
        return false;
    }

    private static String describe(Object v) {
        return v == null ? "null" : v instanceof String s ? "'" + s + "' (String)" : v + " (" + TimeSeriesArray.typeName(v) + ")";
    }
}
