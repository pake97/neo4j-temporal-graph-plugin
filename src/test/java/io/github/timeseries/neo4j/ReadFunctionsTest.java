package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.QueryExecutionException;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

/** Read functions end to end. Each test uses its own playerId; schemas are created once. */
class ReadFunctionsTest {

    static Neo4j neo4j;
    static GraphDatabaseService db;

    @BeforeAll
    static void start() {
        neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer()
                .withProcedure(TimeSeriesProcedures.class).withFunction(TimeSeriesFunctions.class).build();
        db = neo4j.defaultDatabaseService();
        run("CALL timeseries.schema.create('Player','playedMask',['points','minutes'])");
        run("CALL timeseries.schema.create('Athlete','m',['x'])");
    }

    @AfterAll
    static void stop() {
        neo4j.close();
    }

    static List<Map<String, Object>> run(String cypher) {
        return db.executeTransactionally(cypher, Map.of(), r -> r.stream().toList());
    }

    /** Creates a :Player with the given property map literal and evaluates {@code expr} with p bound. */
    static Object eval(String props, String expr) {
        return run("CREATE (p:Player " + props + ") RETURN " + expr + " AS v").get(0).get("v");
    }

    static String error(String props, String expr) {
        return assertThrows(QueryExecutionException.class, () -> eval(props, expr)).getMessage();
    }

    static final String P = "{points:[22,0,31,18], minutes:[30.5,0.0,35.25,28.0], playedMask:[true,false,true,true]}";
    static final String P_INT_MASK = "{points:[22,100,31], minutes:[1.0,2.0,3.0], playedMask:[1,0,1]}";

    // ---------- played ----------

    @Test
    void played() {
        assertEquals(List.of(true, false, true, true),
                eval(P, "[i IN range(0,3) | timeseries.played(p, i)]"));
        assertEquals(List.of(true, false, true), eval(P_INT_MASK, "[i IN range(0,2) | timeseries.played(p, i)]"));
    }

    @Test
    void playedErrors() {
        assertTrue(error("{points:[1,2,3], minutes:[1.0,2.0,3.0], playedMask:[1,2,1]}", "timeseries.played(p, 1)")
                .contains("Mask 'playedMask' has invalid value 2 at index 1; expected 0 or 1"));
        assertTrue(error(P, "timeseries.played(p, -1)").contains("Game index -1 must be non-negative"));
        assertTrue(error(P, "timeseries.played(p, 4)").contains("Game index 4 is outside time-series length 4"));
    }

    // ---------- at ----------

    @Test
    void at() {
        assertEquals(31L, eval(P, "timeseries.at(p, 'points', 2)"));
        assertEquals(35.25, eval(P, "timeseries.at(p, 'minutes', 2)"));
        assertEquals("INTEGER NOT NULL", eval(P, "valueType(timeseries.at(p, 'points', 2))"));
        assertEquals("FLOAT NOT NULL", eval(P, "valueType(timeseries.at(p, 'minutes', 2))"));
        assertNull(eval(P, "timeseries.at(p, 'points', 1)"));
        // zero with played=true is an observation, not missing
        assertEquals(0L, eval("{points:[0,12], minutes:[0.0,1.0], playedMask:[true,true]}", "timeseries.at(p,'points',0)"));
        // physical value 100 hidden by an integer mask
        assertNull(eval(P_INT_MASK, "timeseries.at(p, 'points', 1)"));
        assertEquals(31L, eval(P_INT_MASK, "timeseries.at(p, 'points', 2)"));
    }

    @Test
    void atErrors() {
        assertTrue(error(P, "timeseries.at(p, 'height', 0)")
                .contains("Unknown time-series property 'height' for schema 'Player'"));
        assertTrue(error(P, "timeseries.at(p, 'playedMask', 0)").contains("Unknown time-series property 'playedMask'"));
        assertTrue(error("{points:[1], playedMask:[true]}", "timeseries.at(p, 'minutes', 0)")
                .contains("Missing time-series property 'minutes'"));
        assertTrue(error("{points:[1,2,3,4], minutes:[1.0,2,3,4,5], playedMask:[true,true,true,true,true]}",
                "timeseries.at(p, 'points', 0)")
                .contains("Property 'points' has length 4 but mask 'playedMask' has length 5"));
        assertTrue(error(P, "timeseries.at(p, 'points', 7)").contains("Game index 7 is outside time-series length 4"));

        String none = assertThrows(QueryExecutionException.class,
                () -> run("CREATE (p:Person {points:[1]}) RETURN timeseries.at(p,'points',0)"))
                .getMessage();
        assertTrue(none.contains("No time-series schema registered for entity with labels [Person]"), none);
        String multi = assertThrows(QueryExecutionException.class,
                () -> run("CREATE (p:Player:Athlete) RETURN timeseries.at(p,'points',0)")).getMessage();
        assertTrue(multi.contains("Entity matches multiple time-series schemas: Athlete, Player"), multi);
        String rel = assertThrows(QueryExecutionException.class,
                () -> run("CREATE ()-[r:PLAYED_IN {points:[1]}]->() RETURN timeseries.at(r,'points',0)"))
                .getMessage();
        assertTrue(rel.contains("No time-series schema registered for relationship of type PLAYED_IN"), rel);
    }

    @Test
    void nullArguments() {
        String nullEntity = assertThrows(QueryExecutionException.class,
                () -> run("RETURN timeseries.at(null, 'points', 0)")).getMessage();
        assertTrue(nullEntity.contains("Entity cannot be null"), nullEntity);
        assertTrue(error(P, "timeseries.at(p, null, 0)").contains("Property name cannot be null or empty"));
        assertTrue(error(P, "timeseries.at(p, '', 0)").contains("Property name cannot be null or empty"));
        assertTrue(error(P, "timeseries.at(p, 'points', null)").contains("Game index cannot be null"));
        assertTrue(error(P, "timeseries.played(p, null)").contains("Game index cannot be null"));
        assertTrue(error(P, "timeseries.range(p, 'points', null, 1)").contains("Range start cannot be null"));
        assertTrue(error(P, "timeseries.at('P1', 'points', 0)")
                .contains("Expected a node or relationship but got String"));
    }

    // ---------- series ----------

    @Test
    void series() {
        var masked = "{points:[22,999,31], minutes:[1.5,99.0,2.5], playedMask:[1,0,1]}";
        assertEquals(List.of(22L, 999L, 31L), list(eval(masked, "timeseries.series(p, 'points')")));
        assertEquals(List.of(1.5, 99.0, 2.5), list(eval(masked, "timeseries.series(p, 'minutes')")));
        assertEquals("LIST<INTEGER NOT NULL> NOT NULL", eval(masked, "valueType(timeseries.series(p, 'points'))"));
        assertEquals("LIST<FLOAT NOT NULL> NOT NULL", eval(masked, "valueType(timeseries.series(p, 'minutes'))"));
        // works as a list in Cypher
        assertEquals(31L, eval(masked, "timeseries.series(p, 'points')[2]"));
        assertTrue(error(masked, "timeseries.series(p, 'height')").contains("Unknown time-series property 'height'"));
    }

    @Test
    void zeroLengthSeriesViaJavaApi() {
        String id = createWithJavaApi(new long[0], new double[0], new boolean[0]);
        assertEquals(List.of(), list(evalOn(id, "timeseries.series(p, 'points')")));
        assertEquals(List.of(), list(evalOn(id, "timeseries.range(p, 'points', 0, 0)")));
    }

    /** Non-Cypher primitive types (int[], short[], byte[], float[]) still come back as Cypher lists. */
    @Test
    void everyPrimitiveTypeThroughCypher() {
        for (Object arr : new Object[] {new int[] {1, 2}, new short[] {1, 2}, new byte[] {1, 2}, new long[] {1, 2}}) {
            String id = createWithJavaApi(arr, new double[2], new boolean[] {true, true});
            String type = arr.getClass().getSimpleName();
            assertEquals("LIST<INTEGER NOT NULL> NOT NULL", evalOn(id, "valueType(timeseries.series(p, 'points'))"), type);
            assertEquals(List.of(2L), list(evalOn(id, "timeseries.range(p, 'points', 1, 2)")), type);
            assertEquals(2L, evalOn(id, "timeseries.at(p, 'points', 1)"), type);
        }
        String id = createWithJavaApi(new float[] {1.5f, 2.5f}, new double[2], new boolean[] {true, true});
        assertEquals("LIST<FLOAT NOT NULL> NOT NULL", evalOn(id, "valueType(timeseries.series(p, 'points'))"));
        assertEquals(2.5, evalOn(id, "timeseries.at(p, 'points', 1)"));
    }

    // ---------- range ----------

    @Test
    void range() {
        var s = "{points:[10,20,30,40,50], minutes:[1.0,2.0,3.0,4.0,5.0], playedMask:[1,0,1,1,1]}";
        assertEquals(List.of(20L, 30L, 40L), list(eval(s, "timeseries.range(p, 'points', 1, 4)")));
        assertEquals(List.of(10L, 20L, 30L, 40L, 50L), list(eval(s, "timeseries.range(p, 'points', 0, 5)")));
        assertEquals(List.of(), list(eval(s, "timeseries.range(p, 'points', 2, 2)")));
        assertEquals(List.of(2.0, 3.0), list(eval(s, "timeseries.range(p, 'minutes', 1, 3)")));
        // masked index 1 is still present
        assertEquals(List.of(10L, 20L), list(eval(s, "timeseries.range(p, 'points', 0, 2)")));
        assertTrue(error(s, "timeseries.range(p, 'points', -1, 3)").contains("Range start -1 must be non-negative"));
        assertTrue(error(s, "timeseries.range(p, 'points', 4, 2)").contains("Invalid range [4, 2): end is before start"));
        assertTrue(error(s, "timeseries.range(p, 'points', 0, 100)")
                .contains("Range end 100 is outside time-series length 5"));
    }

    // ---------- helpers ----------

    /**
     * Embedded results hand back the returned primitive array as-is (Bolt clients get a list); normalise to a
     * boxed list of Long/Double, as Cypher sees it.
     */
    static List<Object> list(Object v) {
        if (v instanceof List<?> l) return List.copyOf(l);
        var out = new ArrayList<Object>();
        for (int i = 0; i < Array.getLength(v); i++) out.add(TimeSeriesArray.readNumeric(v, i));
        return out;
    }

    static String createWithJavaApi(Object points, Object minutes, Object mask) {
        try (var tx = db.beginTx()) {
            var n = tx.createNode(Label.label("Player"));
            n.setProperty("points", points);
            n.setProperty("minutes", minutes);
            n.setProperty("playedMask", mask);
            String id = n.getElementId();
            tx.commit();
            return id;
        }
    }

    static Object evalOn(String elementId, String expr) {
        return db.executeTransactionally("MATCH (p) WHERE elementId(p) = $id RETURN " + expr + " AS v",
                Map.of("id", elementId), r -> r.next().get("v"));
    }
}
