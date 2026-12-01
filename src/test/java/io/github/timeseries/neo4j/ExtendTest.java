package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.QueryExecutionException;
import org.neo4j.graphdb.Transaction;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

class ExtendTest {

    static Neo4j neo4j;
    static GraphDatabaseService db;

    @BeforeAll
    static void start() {
        neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer()
                .withProcedure(TimeSeriesProcedures.class).withFunction(TimeSeriesFunctions.class).build();
        db = neo4j.defaultDatabaseService();
        db.executeTransactionally("CALL timeseries.schema.create('Player','playedMask',['points','assists'])");
        db.executeTransactionally("CALL timeseries.game.setup()");
    }

    @AfterAll
    static void stop() {
        neo4j.close();
    }

    @BeforeEach
    void reset() {
        db.executeTransactionally("MATCH (n) WHERE NOT n:_TimeSeriesSchema AND NOT n:_TimeSeriesGameIndex DETACH DELETE n");
    }

    static void registerGames(int n) {
        for (int i = 0; i < n; i++) db.executeTransactionally("CALL timeseries.game.register('G" + i + "')");
    }

    static String player(String props) {
        return db.executeTransactionally("CREATE (p:Player " + props + ") RETURN elementId(p) AS id", Map.of(),
                r -> (String) r.next().get("id"));
    }

    static List<Map<String, Object>> call(String id, String call) {
        return db.executeTransactionally("MATCH (p) WHERE elementId(p) = $id CALL " + call
                + " YIELD elementId RETURN elementId", Map.of("id", id), r -> r.stream().toList());
    }

    static String error(String id, String call) {
        return assertThrows(QueryExecutionException.class, () -> call(id, call)).getMessage();
    }

    static Object prop(String id, String key) {
        return db.executeTransactionally("MATCH (p) WHERE elementId(p) = $id RETURN p[$key] AS v",
                Map.of("id", id, "key", key), r -> r.next().get("v"));
    }

    @Test
    void initializeCurrentUsesGameCount() {
        String empty = player("{}");
        call(empty, "timeseries.initializeCurrent(p, ['points','assists'])"); // zero games
        assertArrayEquals(new long[0], (long[]) prop(empty, "points"));
        assertArrayEquals(new boolean[0], (boolean[]) prop(empty, "playedMask"));

        registerGames(4);
        String id = player("{}");
        call(id, "timeseries.initializeCurrent(p, ['points','assists'])");
        assertArrayEquals(new long[4], (long[]) prop(id, "assists"));
        assertArrayEquals(new boolean[4], (boolean[]) prop(id, "playedMask"));
        assertTrue(error(id, "timeseries.initializeCurrent(p, ['assists','points'])").contains("must equal the statistics"));
    }

    @Test
    void extendPadsAndPreservesValues() {
        String id = player("{points:[10,20], assists:[1,2], playedMask:[true,false]}");
        call(id, "timeseries.extend(p, 4)");
        assertArrayEquals(new long[] {10, 20, 0, 0}, (long[]) prop(id, "points"));
        assertArrayEquals(new long[] {1, 2, 0, 0}, (long[]) prop(id, "assists"));
        assertArrayEquals(new boolean[] {true, false, false, false}, (boolean[]) prop(id, "playedMask"));
        call(id, "timeseries.setGame(p, 3, {points: 7})"); // new index now writable
        assertEquals(7L, ((long[]) prop(id, "points"))[3]);
    }

    @Test
    void extendPreservesPrimitiveTypes() {
        String id = (String) db.executeTransactionally("CREATE (p:Player) RETURN elementId(p) AS id", Map.of(),
                r -> r.next().get("id"));
        try (var tx = db.beginTx()) {
            var n = tx.getNodeByElementId(id);
            n.setProperty("points", new double[] {1.5});
            n.setProperty("assists", new float[] {2.5f});
            n.setProperty("playedMask", new long[] {1});
            tx.commit();
        }
        call(id, "timeseries.extend(p, 3)");
        assertArrayEquals(new double[] {1.5, 0, 0}, (double[]) prop(id, "points"));
        assertArrayEquals(new float[] {2.5f, 0, 0}, (float[]) prop(id, "assists"));
        assertArrayEquals(new long[] {1, 0, 0}, (long[]) prop(id, "playedMask"));
    }

    @Test
    void extendEdgeCasesAndAtomicity() {
        String id = player("{points:[10,20], assists:[1,2], playedMask:[true,false]}");
        call(id, "timeseries.extend(p, 2)"); // no-op
        assertArrayEquals(new long[] {10, 20}, (long[]) prop(id, "points"));
        assertTrue(error(id, "timeseries.extend(p, 1)").contains("Cannot shrink time series of entity " + id
                + " from length 2 to 1; extend never truncates"));
        assertTrue(error(id, "timeseries.extend(p, -1)").contains("Length must be non-negative, got -1"));
        assertTrue(error(id, "timeseries.extend(p, null)").contains("Length cannot be null"));
        assertArrayEquals(new long[] {10, 20}, (long[]) prop(id, "points"));

        String mismatched = player("{points:[10,20], assists:[1], playedMask:[true,false]}");
        assertTrue(error(mismatched, "timeseries.extend(p, 4)")
                .contains("Property 'assists' has length 1 but mask 'playedMask' has length 2"));
        assertArrayEquals(new long[] {10, 20}, (long[]) prop(mismatched, "points")); // nothing grown
        assertArrayEquals(new boolean[] {true, false}, (boolean[]) prop(mismatched, "playedMask"));

        String missing = player("{points:[10,20], playedMask:[true,false]}");
        assertTrue(error(missing, "timeseries.extend(p, 4)").contains("Missing time-series property 'assists'"));
        assertArrayEquals(new long[] {10, 20}, (long[]) prop(missing, "points"));
    }

    @Test
    void extendCurrentAfterRegisteringGames() {
        registerGames(3);
        String id = player("{}");
        call(id, "timeseries.initializeCurrent(p, ['points','assists'])");
        call(id, "timeseries.setGame(p, 2, {points: 31})");
        db.executeTransactionally("CALL timeseries.game.register('G3')");
        db.executeTransactionally("CALL timeseries.game.register('G4')");
        assertEquals(3, ((long[]) prop(id, "points")).length); // registering did not grow the player
        call(id, "timeseries.extendCurrent(p)");
        assertArrayEquals(new long[] {0, 0, 31, 0, 0}, (long[]) prop(id, "points"));
        assertArrayEquals(new long[5], (long[]) prop(id, "assists"));
        assertArrayEquals(new boolean[] {false, false, true, false, false}, (boolean[]) prop(id, "playedMask"));
    }

    /** extend (A, holding the lock) and set (B) on the same player: both changes must survive. */
    @Test
    void extendRacingWithSet() throws Exception {
        String id = player("{points:[1,2,3,4], assists:[0,0,0,0], playedMask:[true,true,true,true]}");
        var pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> b;
            try (Transaction a = db.beginTx()) {
                a.execute("MATCH (p) WHERE elementId(p)=$id CALL timeseries.extend(p, 5) YIELD elementId RETURN elementId",
                        Map.of("id", id)).close();
                b = pool.submit(() -> call(id, "timeseries.set(p, 'points', 3, 40)"));
                ConcurrentWritesTest.awaitBlockedTransaction(db);
                a.commit();
            }
            b.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertArrayEquals(new long[] {1, 2, 3, 40, 0}, (long[]) prop(id, "points"));
        assertArrayEquals(new boolean[] {true, true, true, true, false}, (boolean[]) prop(id, "playedMask"));
    }
}
