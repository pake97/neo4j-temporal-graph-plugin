package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.QueryExecutionException;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

class GameIndexTest {

    static Neo4j neo4j;
    static GraphDatabaseService db;
    static final ExecutorService pool = Executors.newFixedThreadPool(20);

    @BeforeAll
    static void start() {
        neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer()
                .withProcedure(TimeSeriesProcedures.class).withFunction(TimeSeriesFunctions.class).build();
        db = neo4j.defaultDatabaseService();
    }

    @AfterAll
    static void stop() {
        pool.shutdownNow();
        neo4j.close();
    }

    /** Empty graph and no game constraints: tests call timeseries.game.setup() themselves. */
    @BeforeEach
    void reset() {
        run("MATCH (n) DETACH DELETE n");
        for (String c : List.of("timeseries_game_id", "timeseries_game_index", "timeseries_game_index_lock", "my_game_id")) {
            run("DROP CONSTRAINT " + c + " IF EXISTS");
        }
    }

    static List<Map<String, Object>> run(String cypher) {
        return run(cypher, Map.of());
    }

    static List<Map<String, Object>> run(String cypher, Map<String, Object> params) {
        return db.executeTransactionally(cypher, params, r -> r.stream().toList());
    }

    static Object value(String expr) {
        return run("RETURN " + expr + " AS v").get(0).get("v");
    }

    static String error(String cypher) {
        return assertThrows(QueryExecutionException.class, () -> run(cypher)).getMessage();
    }

    static void setup() {
        run("CALL timeseries.game.setup()");
    }

    static long register(String id) {
        return (Long) run("CALL timeseries.game.register($id) YIELD gameIndex RETURN gameIndex", Map.of("id", id))
                .get(0).get("gameIndex");
    }

    static List<String> constraints() {
        return run("SHOW CONSTRAINTS YIELD name, labelsOrTypes, properties RETURN name ORDER BY name").stream()
                .map(r -> (String) r.get("name")).toList();
    }

    @Test
    void setupIsRequiredIdempotentAndCreatesConstraints() {
        assertTrue(error("CALL timeseries.game.register('G001')")
                .contains("Game index is not set up: run CALL timeseries.game.setup() once"));
        var expected = List.of(Map.of("constraint", "timeseries_game_id"), Map.of("constraint", "timeseries_game_index"),
                Map.of("constraint", "timeseries_game_index_lock"));
        assertEquals(expected, run("CALL timeseries.game.setup()"));
        assertEquals(expected, run("CALL timeseries.game.setup()"));
        assertEquals(List.of("timeseries_game_id", "timeseries_game_index", "timeseries_game_index_lock"), constraints());
        assertEquals(1L, value("COUNT { (:_TimeSeriesGameIndex) }"));
        assertTrue(error("CREATE (:Game {gameId:'X', gameIndex:0}), (:Game {gameId:'X', gameIndex:1})")
                .contains("already exists"));
    }

    @Test
    void registerAssignsSequentialIndicesIdempotently() {
        setup();
        assertEquals(List.of(Map.of("gameId", "G001", "gameIndex", 0L)),
                run("CALL timeseries.game.register('G001')"));
        assertEquals(1, register("G002"));
        assertEquals(0, register("G001")); // existing: same index
        assertEquals(2, register("G003"));
        assertEquals(1, register("G002"));
        assertEquals(3L, value("COUNT { (:Game) }"));
    }

    @Test
    void lookups() {
        setup();
        register("G001");
        register("G002");
        register("G003");
        assertEquals(2L, value("timeseries.gameIndex('G003')"));
        assertNull(value("timeseries.gameIndex('nope')"));
        assertEquals("G003", value("timeseries.gameId(2)"));
        assertNull(value("timeseries.gameId(99)"));
        assertEquals(3L, value("timeseries.gameCount()"));
        assertTrue(error("RETURN timeseries.gameId(-1)").contains("Game index -1 must be non-negative"));
        assertTrue(error("RETURN timeseries.gameId(null)").contains("Game index cannot be null"));
        assertTrue(error("RETURN timeseries.gameIndex(null)").contains("Game id cannot be null"));
        assertTrue(error("CALL timeseries.game.register(null)").contains("Game id cannot be null or empty"));
        assertTrue(error("CALL timeseries.game.register('')").contains("Game id cannot be null or empty"));
    }

    @Test
    void emptyGameSpace() {
        assertEquals(0L, value("timeseries.gameCount()"));
        assertNull(value("timeseries.gameIndex('G001')"));
    }

    @Test
    void reusesEquivalentUserConstraint() {
        run("CREATE CONSTRAINT my_game_id FOR (g:Game) REQUIRE g.gameId IS UNIQUE");
        setup();
        register("G001");
        register("G002");
        assertEquals(List.of("my_game_id", "timeseries_game_index", "timeseries_game_index_lock"), constraints());
    }

    @Test
    void preIndexedGamesAreContinued() {
        run("CREATE (:Game {gameId:'G001', gameIndex:0}), (:Game {gameId:'G002', gameIndex:1})");
        setup();
        assertEquals(2, register("G003"));
        assertEquals(1, register("G002"));
    }

    @Test
    void registrationNeverTouchesPlayers() {
        run("CALL timeseries.schema.create('Player','playedMask',['points'])");
        run("CREATE (:Player {playerId:'P1', points:[1,2], playedMask:[true,true]})");
        setup();
        register("G001");
        register("G002");
        register("G003");
        var p = run("MATCH (p:Player) RETURN p.points AS pts, p.playedMask AS m").get(0);
        assertArrayEquals(new long[] {1, 2}, (long[]) p.get("pts"));
        assertArrayEquals(new boolean[] {true, true}, (boolean[]) p.get("m"));
    }

    @Test
    void validateDetectsMalformedGames() {
        assertEquals(List.of(Map.of("valid", true, "errors", List.of())), run("CALL timeseries.game.validate()"));
        run("""
            CREATE (:Game {gameId:'G0', gameIndex:0}), (:Game {gameId:'G1', gameIndex:1}),
                   (:Game {gameIndex:2}), (:Game {gameId:'G3'}), (:Game {gameId:'GN', gameIndex:-1}),
                   (:Game {gameId:'G4', gameIndex:4})""");
        var r = run("CALL timeseries.game.validate()").get(0);
        assertEquals(false, r.get("valid"));
        @SuppressWarnings("unchecked") var errors = String.join("\n", (List<String>) r.get("errors"));
        assertTrue(errors.contains("is missing gameId"), errors);
        assertTrue(errors.contains("is missing gameIndex"), errors);
        assertTrue(errors.contains("has negative gameIndex -1"), errors);
        assertTrue(errors.contains("gameIndex 3 is missing"), errors);
        assertTrue(error("RETURN timeseries.gameCount()").contains("Game index is invalid: "));
    }

    @Test
    void validateDetectsDuplicatesWithoutConstraints() {
        run("CREATE (:Game {gameId:'G0', gameIndex:0}), (:Game {gameId:'G0', gameIndex:0})");
        @SuppressWarnings("unchecked") var errors = (List<String>) run("CALL timeseries.game.validate()").get(0).get("errors");
        assertEquals(2, errors.size());
        assertTrue(errors.get(0).startsWith("Duplicate gameId 'G0'"));
        assertTrue(errors.get(1).startsWith("Duplicate gameIndex 0"));
    }

    @Test
    void gapsBreakGameCountButNotLookups() {
        run("CREATE (:Game {gameId:'G0', gameIndex:0}), (:Game {gameId:'G2', gameIndex:2})");
        assertTrue(error("RETURN timeseries.gameCount()").contains("gameIndex 1 is missing"));
        assertEquals(2L, value("timeseries.gameIndex('G2')"));
    }

    /** 20 threads, 20 distinct ids, released together. */
    @Test
    void concurrentDistinctRegistrationsAreUniqueAndContiguous() throws Exception {
        setup();
        int n = 20;
        var barrier = new CyclicBarrier(n);
        var futures = new ArrayList<Future<Long>>();
        for (int t = 0; t < n; t++) {
            String id = "G" + t;
            futures.add(pool.submit(() -> {
                barrier.await();
                return register(id);
            }));
        }
        var indices = new HashSet<Long>();
        for (var f : futures) indices.add(f.get(60, TimeUnit.SECONDS));
        assertEquals(LongStream.range(0, n).boxed().collect(java.util.stream.Collectors.toSet()), indices);
        assertEquals((long) n, value("timeseries.gameCount()"));
        assertEquals(List.of(Map.of("valid", true, "errors", List.of())), run("CALL timeseries.game.validate()"));
    }

    @Test
    void concurrentSameIdCreatesOneGame() throws Exception {
        setup();
        register("G0");
        int n = 20;
        var barrier = new CyclicBarrier(n);
        var futures = new ArrayList<Future<Long>>();
        for (int t = 0; t < n; t++) {
            futures.add(pool.submit(() -> {
                barrier.await();
                return register("SAME");
            }));
        }
        for (var f : futures) assertEquals(1L, f.get(60, TimeUnit.SECONDS));
        assertEquals(1L, value("COUNT { (g:Game {gameId:'SAME'}) }"));
        assertEquals(2L, value("timeseries.gameCount()"));
    }
}
