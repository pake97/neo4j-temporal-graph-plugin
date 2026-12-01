package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.QueryExecutionException;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

class WriteProceduresTest {

    static Neo4j neo4j;
    static GraphDatabaseService db;

    @BeforeAll
    static void start() {
        neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer()
                .withProcedure(TimeSeriesProcedures.class).withFunction(TimeSeriesFunctions.class).build();
        db = neo4j.defaultDatabaseService();
        run("CALL timeseries.schema.create('Player','playedMask',['points','assists','minutes'])", Map.of());
        run("CALL timeseries.schema.create('Athlete','m',['x'])", Map.of());
    }

    @AfterAll
    static void stop() {
        neo4j.close();
    }

    static List<Map<String, Object>> run(String cypher, Map<String, Object> params) {
        return db.executeTransactionally(cypher, params, r -> r.stream().toList());
    }

    /** Creates a node and returns its elementId. */
    static String create(String pattern) {
        return (String) run("CREATE (p" + pattern + ") RETURN elementId(p) AS id", Map.of()).get(0).get("id");
    }

    static String player(String props) {
        return create(":Player " + props);
    }

    static final String P = "{points:[10,20,30,40], assists:[1,2,3,4], minutes:[1.5,2.5,3.5,4.5], "
            + "playedMask:[true,true,false,true]}";

    /** Runs a procedure call on node $id. */
    static List<Map<String, Object>> call(String id, String call) {
        return run("MATCH (p) WHERE elementId(p) = $id CALL " + call + " YIELD elementId RETURN elementId",
                Map.of("id", id));
    }

    static String error(String id, String call) {
        return assertThrows(QueryExecutionException.class, () -> call(id, call)).getMessage();
    }

    static Map<String, Object> props(String id) {
        return run("MATCH (p) WHERE elementId(p) = $id RETURN properties(p) AS m", Map.of("id", id)).get(0)
                .get("m") instanceof Map<?, ?> m ? copy(m) : null;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> copy(Map<?, ?> m) {
        return new HashMap<>((Map<String, Object>) m);
    }

    static Object prop(String id, String key) {
        return props(id).get(key);
    }

    /** Asserts nothing about the node changed. */
    static void assertUnchanged(Map<String, Object> before, String id) {
        var after = props(id);
        assertEquals(before.keySet(), after.keySet());
        before.forEach((k, v) -> assertTrue(java.util.Objects.deepEquals(v, after.get(k)), k));
    }

    // ---------- initialize ----------

    @Test
    void initialize() {
        String id = player("{playerId:'init'}");
        assertEquals(List.of(Map.of("elementId", id)),
                call(id, "timeseries.initialize(p, ['points','assists','minutes'], 100)"));
        assertArrayEquals(new long[100], (long[]) prop(id, "points"));
        assertArrayEquals(new long[100], (long[]) prop(id, "minutes"));
        assertArrayEquals(new boolean[100], (boolean[]) prop(id, "playedMask"));
        assertEquals("init", prop(id, "playerId"));
        assertEquals(true, run("MATCH (p) WHERE elementId(p)=$id CALL timeseries.validate(p) YIELD valid RETURN valid",
                Map.of("id", id)).get(0).get("valid"));
    }

    @Test
    void initializeZeroLength() {
        String id = player("{}");
        call(id, "timeseries.initialize(p, ['points','assists','minutes'], 0)");
        assertArrayEquals(new long[0], (long[]) prop(id, "points"));
        assertArrayEquals(new boolean[0], (boolean[]) prop(id, "playedMask"));
        assertEquals(0L, run("MATCH (p) WHERE elementId(p)=$id RETURN timeseries.count(p,'points',0,0) AS c",
                Map.of("id", id)).get(0).get("c"));
    }

    @Test
    void initializeErrors() {
        String id = player("{}");
        assertTrue(error(id, "timeseries.initialize(p, ['points','assists','minutes'], -1)")
                .contains("Length must be non-negative, got -1"));
        assertTrue(error(id, "timeseries.initialize(p, ['points','minutes','assists'], 3)")
                .contains("must equal the statistics of schema 'Player' in the same order: [points, assists, minutes]"));
        assertTrue(error(id, "timeseries.initialize(p, ['points','assists'], 3)").contains("must equal the statistics"));
        assertTrue(error(id, "timeseries.initialize(p, ['points','assists','minutes','steals'], 3)")
                .contains("must equal the statistics"));
        assertTrue(error(id, "timeseries.initialize(p, null, 3)").contains("Statistics list cannot be null"));
        assertTrue(error(id, "timeseries.initialize(p, ['points','assists','minutes'], null)")
                .contains("Length cannot be null"));
        assertEquals(Map.of(), props(id)); // nothing was written by any failed call

        String withMask = player("{playedMask:[true]}");
        assertTrue(error(withMask, "timeseries.initialize(p, ['points','assists','minutes'], 3)")
                .contains("Time-series property 'playedMask' already exists on entity " + withMask));
        String withStat = player("{name:'x', assists:[5]}");
        var before = props(withStat);
        assertTrue(error(withStat, "timeseries.initialize(p, ['points','assists','minutes'], 3)")
                .contains("Time-series property 'assists' already exists"));
        assertUnchanged(before, withStat); // atomic: 'points' was not created either

        assertTrue(error(create(":Person"), "timeseries.initialize(p, ['points'], 3)")
                .contains("No time-series schema registered for entity with labels [Person]"));
        assertTrue(error(create(":Player:Athlete"), "timeseries.initialize(p, ['x'], 3)")
                .contains("Entity matches multiple time-series schemas: Athlete, Player"));
        assertTrue(assertThrows(QueryExecutionException.class,
                () -> run("CALL timeseries.initialize(null, ['points'], 3)", Map.of())).getMessage()
                .contains("Entity cannot be null"));
    }

    // ---------- set ----------

    @Test
    void set() {
        String id = player(P);
        call(id, "timeseries.set(p, 'points', 1, 99)");
        call(id, "timeseries.set(p, 'points', 2, 0)");
        call(id, "timeseries.set(p, 'points', 3, -5)");
        call(id, "timeseries.set(p, 'minutes', 0, 7.25)");
        call(id, "timeseries.set(p, 'minutes', 1, 8)"); // integer into double[] is widened
        assertArrayEquals(new long[] {10, 99, 0, -5}, (long[]) prop(id, "points"));
        assertArrayEquals(new double[] {7.25, 8.0, 3.5, 4.5}, (double[]) prop(id, "minutes"));
        // mask untouched: index 2 was unplayed and stays unplayed
        assertArrayEquals(new boolean[] {true, true, false, true}, (boolean[]) prop(id, "playedMask"));
    }

    @Test
    void setFloatArrayKeepsFloat() {
        String id = (String) db.executeTransactionally("CREATE (p:Player) RETURN elementId(p) AS id", Map.of(),
                r -> r.next().get("id"));
        try (var tx = db.beginTx()) {
            var n = tx.getNodeByElementId(id);
            n.setProperty("points", new int[] {1, 2});
            n.setProperty("assists", new long[2]);
            n.setProperty("minutes", new float[] {1f, 2f});
            n.setProperty("playedMask", new long[] {1, 0});
            tx.commit();
        }
        call(id, "timeseries.set(p, 'minutes', 1, 2.5)");
        call(id, "timeseries.set(p, 'points', 1, 7)");
        assertArrayEquals(new float[] {1f, 2.5f}, (float[]) prop(id, "minutes"));
        assertArrayEquals(new int[] {1, 7}, (int[]) prop(id, "points"));
        assertTrue(error(id, "timeseries.set(p, 'points', 0, 3000000000)")
                .contains("Invalid value for 'points': value 3000000000 is outside the range of int[]"));
    }

    @Test
    void setErrors() {
        String id = player(P);
        var before = props(id);
        assertTrue(error(id, "timeseries.set(p, 'points', 0, 31.5)")
                .contains("Invalid value for 'points': FLOAT value 31.5 cannot be stored in integer array long[]"));
        assertTrue(error(id, "timeseries.set(p, 'points', 0, '31')").contains("expected an INTEGER or FLOAT but got String"));
        assertTrue(error(id, "timeseries.set(p, 'height', 0, 1)")
                .contains("Unknown time-series property 'height' for schema 'Player'"));
        assertTrue(error(id, "timeseries.set(p, 'playedMask', 0, 1)").contains("Unknown time-series property 'playedMask'"));
        assertTrue(error(id, "timeseries.set(p, 'points', 4, 1)").contains("Game index 4 is outside time-series length 4"));
        assertTrue(error(id, "timeseries.set(p, 'points', -1, 1)").contains("Game index -1 must be non-negative"));
        assertTrue(error(id, "timeseries.set(p, null, 0, 1)").contains("Property name cannot be null or empty"));
        assertTrue(error(id, "timeseries.set(p, 'points', null, 1)").contains("Game index cannot be null"));
        assertTrue(error(id, "timeseries.set(p, 'points', 0, null)").contains("Value cannot be null"));
        assertUnchanged(before, id);

        String bad = player("{points:[1,2,3], assists:[1,2,3,4], minutes:[1.0,2,3,4], playedMask:[1,1,1,1]}");
        assertTrue(error(bad, "timeseries.set(p, 'points', 0, 5)")
                .contains("Property 'points' has length 3 but mask 'playedMask' has length 4"));
        assertArrayEquals(new long[] {1, 2, 3}, (long[]) prop(bad, "points")); // not resized or repaired
    }

    // ---------- setPlayed / clearGame ----------

    @Test
    void setPlayedBooleanMask() {
        String id = player(P);
        call(id, "timeseries.setPlayed(p, 2, true)");
        call(id, "timeseries.setPlayed(p, 0, false)");
        call(id, "timeseries.setPlayed(p, 0, false)"); // idempotent
        assertArrayEquals(new boolean[] {false, true, true, true}, (boolean[]) prop(id, "playedMask"));
        assertArrayEquals(new long[] {10, 20, 30, 40}, (long[]) prop(id, "points"));
        assertArrayEquals(new long[] {1, 2, 3, 4}, (long[]) prop(id, "assists"));
    }

    @Test
    void setPlayedPreservesLegacyIntegerMask() {
        String id = player("{points:[1,2,3], assists:[1,2,3], minutes:[1.0,2,3], playedMask:[1,0,1]}");
        call(id, "timeseries.setPlayed(p, 1, true)");
        call(id, "timeseries.clearGame(p, 0)");
        assertArrayEquals(new long[] {0, 1, 1}, (long[]) prop(id, "playedMask"));
    }

    @Test
    void setPlayedErrors() {
        String bad = player("{points:[1,2,3], assists:[1,2,3], minutes:[1.0,2,3], playedMask:[1,2,1]}");
        assertTrue(error(bad, "timeseries.setPlayed(p, 0, true)")
                .contains("Mask 'playedMask' has invalid value 2 at index 1; expected 0 or 1"));
        assertArrayEquals(new long[] {1, 2, 1}, (long[]) prop(bad, "playedMask")); // corruption not repaired
        String id = player(P);
        assertTrue(error(id, "timeseries.setPlayed(p, 9, true)").contains("Game index 9 is outside time-series length 4"));
        assertTrue(error(id, "timeseries.setPlayed(p, 0, null)").contains("played cannot be null"));
        assertTrue(error(id, "timeseries.clearGame(p, -1)").contains("Game index -1 must be non-negative"));
    }

    @Test
    void clearGameKeepsPhysicalValues() {
        String id = player(P);
        call(id, "timeseries.clearGame(p, 1)");
        call(id, "timeseries.clearGame(p, 2)"); // already unplayed: no error
        var r = run("MATCH (p) WHERE elementId(p)=$id RETURN timeseries.at(p,'points',1) AS at, "
                + "timeseries.series(p,'points') AS raw, timeseries.played(p,2) AS played2", Map.of("id", id)).get(0);
        assertNull(r.get("at"));
        assertArrayEquals(new long[] {10, 20, 30, 40}, (long[]) r.get("raw"));
        assertEquals(false, r.get("played2"));
        assertArrayEquals(new boolean[] {true, false, false, true}, (boolean[]) prop(id, "playedMask"));
    }

    // ---------- setGame ----------

    @Test
    void setGameSeveralAndPartial() {
        String id = player(P);
        call(id, "timeseries.setGame(p, 2, {points: 31, assists: 9, minutes: 33.5})");
        assertArrayEquals(new long[] {10, 20, 31, 40}, (long[]) prop(id, "points"));
        assertArrayEquals(new long[] {1, 2, 9, 4}, (long[]) prop(id, "assists"));
        assertArrayEquals(new double[] {1.5, 2.5, 33.5, 4.5}, (double[]) prop(id, "minutes"));
        assertArrayEquals(new boolean[] {true, true, true, true}, (boolean[]) prop(id, "playedMask"));

        // partial map, one statistic, on an unplayed game: others untouched
        String partial = player(P);
        call(partial, "timeseries.setGame(p, 2, {points: 0})");
        assertArrayEquals(new long[] {10, 20, 0, 40}, (long[]) prop(partial, "points"));
        assertArrayEquals(new long[] {1, 2, 3, 4}, (long[]) prop(partial, "assists"));
        assertArrayEquals(new double[] {1.5, 2.5, 3.5, 4.5}, (double[]) prop(partial, "minutes"));
        assertEquals(0L, run("MATCH (p) WHERE elementId(p)=$id RETURN timeseries.at(p,'points',2) AS v",
                Map.of("id", partial)).get(0).get("v"));
    }

    @Test
    void setGameCorrection() {
        String id = player(P);
        call(id, "timeseries.setGame(p, 1, {points: 31, assists: 7})");
        call(id, "timeseries.setGame(p, 1, {points: 29})");
        assertArrayEquals(new long[] {10, 29, 30, 40}, (long[]) prop(id, "points"));
        assertArrayEquals(new long[] {1, 7, 3, 4}, (long[]) prop(id, "assists"));
        assertEquals(true, ((boolean[]) prop(id, "playedMask"))[1]);
    }

    @Test
    void setGameAtomicOnInvalidValue() {
        // spec: points[2]=10, assists[2]=3, mask[2]=false; {points:20, assists:invalid} must change nothing
        String id = player("{points:[0,0,10], assists:[0,0,3], minutes:[0.0,0.0,0.0], playedMask:[true,true,false]}");
        var before = props(id);
        for (String bad : List.of("{points: 20, assists: 'x'}", "{points: 20, assists: 2.5}", "{points: 20, assists: null}",
                "{points: 20, height: 1}", "{points: 20, playedMask: true}")) {
            error(id, "timeseries.setGame(p, 2, " + bad + ")");
            assertUnchanged(before, id);
        }
        assertTrue(error(id, "timeseries.setGame(p, 2, {points: 20, playedMask: true})")
                .contains("Mask property 'playedMask' cannot be set through setGame"));
        assertTrue(error(id, "timeseries.setGame(p, 2, {points: 20, assists: null})")
                .contains("Value for 'assists' cannot be null"));
        assertTrue(error(id, "timeseries.setGame(p, 2, {})").contains("setGame requires at least one statistic"));
        assertTrue(error(id, "timeseries.setGame(p, 2, null)").contains("Statistics map cannot be null"));
        assertTrue(error(id, "timeseries.setGame(p, 3, {points: 1})").contains("Game index 3 is outside time-series length 3"));
        assertUnchanged(before, id);
    }

    @Test
    void setGameLengthMismatchFails() {
        String id = player("{points:[1,2], assists:[1,2,3], minutes:[1.0,2,3], playedMask:[1,1,1]}");
        var before = props(id);
        assertTrue(error(id, "timeseries.setGame(p, 0, {assists: 5, points: 5})")
                .contains("Property 'points' has length 2 but mask 'playedMask' has length 3"));
        assertUnchanged(before, id);
    }

    /** A failure later in the same transaction rolls back an earlier successful setGame. */
    @Test
    void transactionRollback() {
        String id = player(P);
        var before = props(id);
        assertThrows(QueryExecutionException.class, () -> run("""
                MATCH (p) WHERE elementId(p) = $id
                CALL timeseries.setGame(p, 2, {points: 99}) YIELD elementId
                WITH p CALL timeseries.set(p, 'points', 0, 'oops') YIELD elementId AS e2
                RETURN e2""", Map.of("id", id)));
        assertUnchanged(before, id);
        try (var tx = db.beginTx()) {
            tx.execute("MATCH (p) WHERE elementId(p) = $id CALL timeseries.setGame(p, 2, {points: 99}) YIELD elementId "
                    + "RETURN elementId", Map.of("id", id)).close();
            tx.rollback();
        }
        assertUnchanged(before, id);
    }
}
