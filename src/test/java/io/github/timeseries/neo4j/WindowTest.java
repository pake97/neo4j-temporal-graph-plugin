package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.QueryExecutionException;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

class WindowTest {

    static Neo4j neo4j;
    static GraphDatabaseService db;

    @BeforeAll
    static void start() {
        neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer()
                .withProcedure(TimeSeriesProcedures.class).withFunction(TimeSeriesFunctions.class).build();
        db = neo4j.defaultDatabaseService();
        run("CALL timeseries.schema.create('Player','playedMask',['points','assists','minutes'])");
        run("CALL timeseries.schema.create('Athlete','m',['x'])");
        run("CALL timeseries.game.setup()");
    }

    @AfterAll
    static void stop() {
        neo4j.close();
    }

    /** No players; three registered games. */
    @BeforeEach
    void reset() {
        run("MATCH (n) WHERE n:Player OR n:Game OR n:Athlete DETACH DELETE n");
        for (int i = 0; i < 3; i++) run("CALL timeseries.game.register('G" + i + "')");
    }

    static List<Map<String, Object>> run(String cypher) {
        return db.executeTransactionally(cypher, Map.of(), r -> r.stream().toList());
    }

    static String create(String props) {
        return (String) run("CREATE (p:Player " + props + ") RETURN elementId(p) AS id").get(0).get("id");
    }

    static final String P1 = "{points:[10,20,30], assists:[1,2,3], minutes:[1.5,2.5,3.5], playedMask:[true,false,true]}";

    /** Rows keyed by elementId; every row is checked against the ML shape invariants. */
    static Map<Object, Map<String, Object>> window(long start, long end, String stats) {
        int features = stats.split(",").length;
        var rows = run("CALL timeseries.window('Player', " + start + ", " + end + ", " + stats + ")");
        for (var r : rows) {
            assertEquals((end - start) * features, ((List<?>) r.get("values")).size(), "values.size == T * F");
            assertEquals(end - start, ((List<?>) r.get("mask")).size(), "mask.size == T");
        }
        return rows.stream().collect(Collectors.toMap(r -> r.get("elementId"), Function.identity()));
    }

    static String error(String args) {
        return assertThrows(QueryExecutionException.class, () -> run("CALL timeseries.window(" + args + ")"))
                .getMessage();
    }

    @Test
    void fullWindowIsGameMajor() {
        String p = create(P1);
        assertEquals(Map.of("elementId", p, "values", List.of(10L, 1L, 20L, 2L, 30L, 3L), "mask", List.of(true, false, true)),
                window(0, 3, "['points','assists']").get(p));
    }

    @Test
    void requestOrderAndSubrange() {
        String p = create(P1);
        assertEquals(List.of(1L, 10L, 2L, 20L, 3L, 30L), window(0, 3, "['assists','points']").get(p).get("values"));
        var sub = window(1, 3, "['points','assists']").get(p);
        assertEquals(List.of(20L, 2L, 30L, 3L), sub.get("values"));
        assertEquals(List.of(false, true), sub.get("mask"));
    }

    @Test
    void rawMaskedValuesAndZeros() {
        String masked = create("{points:[10,999,30], assists:[0,0,0], minutes:[0.0,0,0], playedMask:[1,0,1]}");
        String zero = create("{points:[0,0,0], assists:[0,0,0], minutes:[0.0,0,0], playedMask:[true,true,true]}");
        var rows = window(0, 3, "['points']");
        assertEquals(List.of(10L, 999L, 30L), rows.get(masked).get("values"));
        assertEquals(List.of(true, false, true), rows.get(masked).get("mask"));
        assertEquals(List.of(0L), window(0, 1, "['points']").get(zero).get("values"));
        assertEquals(List.of(true), window(0, 1, "['points']").get(zero).get("mask"));
    }

    @Test
    void mixedNumericTypes() {
        String p = create("{points:[20,18,0], assists:[0,0,0], minutes:[32.5,29.75,0.0], playedMask:[true,true,true]}");
        var r = run("CALL timeseries.window('Player', 0, 2, ['points','minutes']) YIELD values "
                + "RETURN values, [v IN values | valueType(v)] AS types").get(0);
        assertEquals(List.of(20L, 32.5, 18L, 29.75), r.get("values"));
        assertEquals(List.of("INTEGER NOT NULL", "FLOAT NOT NULL", "INTEGER NOT NULL", "FLOAT NOT NULL"), r.get("types"));
        assertNotNull(window(0, 2, "['points','minutes']").get(p));
    }

    @Test
    void emptyWindows() {
        String p = create(P1);
        assertEquals(Map.of("elementId", p, "values", List.of(), "mask", List.of()), window(2, 2, "['points']").get(p));
        assertEquals(Map.of("elementId", p, "values", List.of(), "mask", List.of()), window(3, 3, "['points']").get(p));
        assertTrue(error("'Player', 4, 4, ['points']").contains("Window end 4 exceeds gameCount 3 (valid indices 0..2)"));
        // empty window still requires the player to cover the coordinate
        run("CALL timeseries.game.register('G3')");
        assertTrue(error("'Player', 4, 4, ['points']").contains("has time-series length 3 but window requires end index 4"));
    }

    @Test
    void schemaChosenByRequestedLabel() {
        run("CREATE (:Player:Athlete {points:[1,2,3], assists:[1,2,3], minutes:[1.0,2,3], playedMask:[1,1,1], x:[7,8,9], m:[1,0,1]})");
        assertEquals(List.of(7L, 8L, 9L), run("CALL timeseries.window('Athlete', 0, 3, ['x'])").get(0).get("values"));
        assertEquals(List.of(), run("MATCH (n:Team) RETURN n")); // sanity
    }

    @Test
    void emptyPopulation() {
        assertEquals(List.of(), run("CALL timeseries.window('Player', 0, 3, ['points'])"));
    }

    @Test
    void invalidInputs() {
        create(P1);
        assertTrue(error("null, 0, 1, ['points']").contains("Label cannot be null or empty"));
        assertTrue(error("'Player', null, 1, ['points']").contains("Window start cannot be null"));
        assertTrue(error("'Player', 0, null, ['points']").contains("Window end cannot be null"));
        assertTrue(error("'Player', -1, 1, ['points']").contains("Window start -1 must be non-negative"));
        assertTrue(error("'Player', 2, 1, ['points']").contains("Invalid window [2, 1): end is before start"));
        assertTrue(error("'Player', 0, 4, ['points']").contains("Window end 4 exceeds gameCount 3"));
        assertTrue(error("'Player', 0, 1, []").contains("Statistics list must not be empty"));
        assertTrue(error("'Player', 0, 1, ['points','points']").contains("Duplicate statistic 'points' in request"));
        assertTrue(error("'Player', 0, 1, ['height']").contains("Unknown time-series property 'height' for schema 'Player'"));
        assertTrue(error("'Player', 0, 1, ['playedMask']").contains("Unknown time-series property 'playedMask'"));
        assertTrue(error("'Team', 0, 1, ['points']").contains("No time-series schema registered for label 'Team'"));
        run("CREATE (:Game {gameId:'G9', gameIndex:9})");
        assertTrue(error("'Player', 0, 1, ['points']").contains("Game index is invalid: "));
        run("MATCH (g:Game {gameId:'G9'}) DELETE g");
        run("MATCH (l:_TimeSeriesGameIndex) DELETE l");
        try {
            assertTrue(error("'Player', 0, 1, ['points']").contains("Game index is not set up"));
        } finally {
            run("CALL timeseries.game.setup()");
        }
    }

    @Test
    void shortOrCorruptPlayersFail() {
        String shortP = create("{points:[1,2], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        assertTrue(error("'Player', 0, 3, ['points']").contains("Entity '" + shortP
                + "' has time-series length 2 but window requires end index 3; extend it first"));
        assertEquals(1, run("CALL timeseries.window('Player', 0, 2, ['points'])").size());
        run("MATCH (p:Player) DETACH DELETE p");

        create("{points:[1,2,3], minutes:[1.0,2,3], playedMask:[true,true,true]}");
        assertTrue(error("'Player', 0, 3, ['points','assists']").contains("Missing time-series property 'assists'"));
        run("MATCH (p:Player) DETACH DELETE p");

        create("{points:[1,2], assists:[1,2,3], minutes:[1.0,2,3], playedMask:[true,true,true]}");
        assertTrue(error("'Player', 0, 1, ['points']").contains("Property 'points' has length 2 but mask 'playedMask' has length 3"));
        run("MATCH (p:Player) DETACH DELETE p");

        create("{points:['a','b','c'], assists:[1,2,3], minutes:[1.0,2,3], playedMask:[true,true,true]}");
        assertTrue(error("'Player', 0, 3, ['points']").contains("Property 'points' has unsupported type String[]"));
        run("MATCH (p:Player) DETACH DELETE p");

        create("{points:[1,2,3], assists:[1,2,3], minutes:[1.0,2,3], playedMask:[1,5,1]}");
        assertTrue(error("'Player', 0, 3, ['points']").contains("Mask 'playedMask' has invalid value 5 at index 1"));
    }

    @Test
    void corruptNodeAfterValidOnesFailsWholeQuery() {
        create(P1);
        create(P1);
        create("{points:[1,2,3], assists:[1,2,3], minutes:[1.0,2,3]}"); // no mask, scanned last
        assertThrows(QueryExecutionException.class, () -> db.executeTransactionally(
                "CALL timeseries.window('Player', 0, 3, ['points']) YIELD elementId RETURN elementId", Map.of(), r -> {
                    while (r.hasNext()) r.next();
                    return null;
                }));
    }

    @Test
    void streamsWithLimitOverLargeLabel() {
        run("UNWIND range(1, 20000) AS i CREATE (:Player {points:[i,i,i], assists:[0,0,0], minutes:[0.0,0,0], "
                + "playedMask:[true,false,true]})");
        assertEquals(10, run("CALL timeseries.window('Player', 0, 2, ['points','assists']) YIELD elementId, values, mask "
                + "RETURN elementId LIMIT 10").size());
        assertEquals(20000L, run("MATCH (p:Player) RETURN count(p) AS c").get(0).get("c"));
    }

    @Test
    void readmeExampleWithGameCountArgument() {
        String p = create("{points:[22,0,31], assists:[5,0,9], minutes:[30.0,0.0,35.0], playedMask:[1,0,1]}");
        var rows = run("CALL timeseries.window('Player', 0, timeseries.gameCount(), ['points','assists']) "
                + "YIELD elementId, values, mask RETURN elementId, values, mask");
        assertEquals(List.of(Map.of("elementId", p, "values", List.of(22L, 5L, 0L, 0L, 31L, 9L),
                "mask", List.of(true, false, true))), rows);
    }
}
