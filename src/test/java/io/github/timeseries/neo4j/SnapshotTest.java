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

class SnapshotTest {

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

    /** No players or games; two registered games by default. */
    @BeforeEach
    void reset() {
        run("MATCH (n) WHERE n:Player OR n:Game OR n:Athlete DETACH DELETE n");
        games(2);
    }

    static void games(int n) {
        run("MATCH (g:Game) DETACH DELETE g");
        for (int i = 0; i < n; i++) run("CALL timeseries.game.register('G" + i + "')");
    }

    static List<Map<String, Object>> run(String cypher) {
        return db.executeTransactionally(cypher, Map.of(), r -> r.stream().toList());
    }

    static String create(String pattern) {
        return (String) run("CREATE (p" + pattern + ") RETURN elementId(p) AS id").get(0).get("id");
    }

    static Map<Object, Map<String, Object>> snapshot(String args) {
        return run("CALL timeseries.snapshot(" + args + ")").stream()
                .collect(Collectors.toMap(r -> r.get("elementId"), Function.identity()));
    }

    static String error(String args) {
        return assertThrows(QueryExecutionException.class, () -> run("CALL timeseries.snapshot(" + args + ")"))
                .getMessage();
    }

    static Map<String, Object> row(Object id, List<?> values, boolean played) {
        return Map.of("elementId", id, "values", values, "played", played);
    }

    @Test
    void basicRawValuesAndMask() {
        String p1 = create(":Player {points:[10,20], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        String p2 = create(":Player {points:[5,7], assists:[3,4], minutes:[1.0,2.0], playedMask:[true,false]}");
        var rows = snapshot("'Player', 1, ['points','assists']");
        assertEquals(Map.of(p1, row(p1, List.of(20L, 2L), true), p2, row(p2, List.of(7L, 4L), false)), rows);
        // first game
        assertEquals(row(p2, List.of(5L, 3L), true), snapshot("'Player', 0, ['points','assists']").get(p2));
    }

    @Test
    void requestOrderIsFeatureOrder() {
        String p = create(":Player {points:[10,20], assists:[1,2], minutes:[1.5,2.5], playedMask:[true,true]}");
        assertEquals(List.of(2L, 20L), snapshot("'Player', 1, ['assists','points']").get(p).get("values"));
        assertEquals(List.of(2.5, 2L, 20L),
                snapshot("'Player', 1, ['minutes','assists','points']").get(p).get("values"));
    }

    @Test
    void mixedNumericTypesKeepIntegerAndFloat() {
        create(":Player {points:[31,0], assists:[9,0], minutes:[34.5,0.0], playedMask:[true,true]}");
        var r = run("CALL timeseries.snapshot('Player', 0, ['points','minutes']) YIELD values "
                + "RETURN values, valueType(values) AS t, [v IN values | valueType(v)] AS each").get(0);
        assertEquals(List.of(31L, 34.5), r.get("values"));
        assertEquals(List.of("INTEGER NOT NULL", "FLOAT NOT NULL"), r.get("each"));
        assertEquals("LIST<INTEGER NOT NULL | FLOAT NOT NULL> NOT NULL", r.get("t"));
    }

    @Test
    void maskedRawValueAndZeroObservation() {
        String masked = create(":Player {points:[1,999], assists:[1,999], minutes:[1.0,9.0], playedMask:[1,0]}");
        String zero = create(":Player {points:[1,0], assists:[1,0], minutes:[1.0,0.0], playedMask:[true,true]}");
        var rows = snapshot("'Player', 1, ['points']");
        assertEquals(row(masked, List.of(999L), false), rows.get(masked));
        assertEquals(row(zero, List.of(0L), true), rows.get(zero));
    }

    @Test
    void schemaChosenByRequestedLabelOnly() {
        String both = create(":Player:Athlete {points:[1,2], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true], "
                + "x:[7,8], m:[true,false]}");
        assertEquals(row(both, List.of(2L), true), snapshot("'Player', 1, ['points']").get(both));
        assertEquals(row(both, List.of(8L), false), snapshot("'Athlete', 1, ['x']").get(both));
    }

    @Test
    void emptyPopulationReturnsNoRows() {
        assertEquals(List.of(), run("CALL timeseries.snapshot('Player', 0, ['points'])"));
    }

    @Test
    void argumentAndSchemaErrors() {
        create(":Player {points:[1,2], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        assertTrue(error("'Team', 0, ['points']").contains("No time-series schema registered for label 'Team'"));
        assertTrue(error("null, 0, ['points']").contains("Label cannot be null or empty"));
        assertTrue(error("'Player', 0, []").contains("Statistics list must not be empty"));
        assertTrue(error("'Player', 0, null").contains("Statistics list cannot be null"));
        assertTrue(error("'Player', 0, ['points','points']").contains("Duplicate statistic 'points' in request"));
        assertTrue(error("'Player', 0, ['height']").contains("Unknown time-series property 'height' for schema 'Player'"));
        assertTrue(error("'Player', 0, ['points', null]").contains("Property name cannot be null or empty"));
        assertTrue(error("'Player', 0, ['playedMask']").contains("Unknown time-series property 'playedMask'"));
        assertTrue(error("'Player', null, ['points']").contains("Game index cannot be null"));
        assertTrue(error("'Player', -1, ['points']").contains("Game index -1 must be non-negative"));
    }

    @Test
    void gameIndexMustExist() {
        create(":Player {points:[1,2,3], assists:[1,2,3], minutes:[1.0,2,3], playedMask:[true,true,true]}");
        assertEquals(1, run("CALL timeseries.snapshot('Player', 1, ['points'])").size()); // last game
        assertTrue(error("'Player', 2, ['points']").contains("Game index 2 does not exist: gameCount is 2 (valid indices 0..1)"));
        games(0);
        assertTrue(error("'Player', 0, ['points']").contains("gameCount is 0 (no games registered)"));
        run("CREATE (:Game {gameId:'G0', gameIndex:0}), (:Game {gameId:'G2', gameIndex:2})");
        assertTrue(error("'Player', 0, ['points']").contains("Game index is invalid: "));
    }

    @Test
    void requiresGameSetup() {
        run("MATCH (l:_TimeSeriesGameIndex) DELETE l");
        try {
            assertTrue(error("'Player', 0, ['points']").contains("Game index is not set up"));
        } finally {
            run("CALL timeseries.game.setup()");
        }
    }

    @Test
    void shortOrCorruptPlayersFailTheQuery() {
        create(":Player {points:[1,2], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        String shortP = create(":Player {points:[1], assists:[1], minutes:[1.0], playedMask:[true]}");
        assertTrue(error("'Player', 1, ['points']").contains("Entity '" + shortP
                + "' has time-series length 1 but snapshot requires game index 1; extend it first"));
        assertEquals(2, run("CALL timeseries.snapshot('Player', 0, ['points'])").size()); // fine at index 0
        run("MATCH (p) WHERE elementId(p) = '" + shortP + "' DETACH DELETE p");

        create(":Player {points:[1], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        assertTrue(error("'Player', 1, ['points']").contains("Property 'points' has length 1 but mask 'playedMask' has length 2"));
        assertEquals(2, run("CALL timeseries.snapshot('Player', 1, ['assists'])").size()); // untouched stats ignored
        run("MATCH (p:Player) DETACH DELETE p");

        create(":Player {points:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        assertTrue(error("'Player', 1, ['points','assists']").contains("Missing time-series property 'assists'"));
        run("MATCH (p:Player) DETACH DELETE p");

        create(":Player {points:[1,2], assists:[1,2], minutes:[1.0,2.0], playedMask:[1,7]}");
        assertTrue(error("'Player', 1, ['points']").contains("Mask 'playedMask' has invalid value 7 at index 1"));
    }

    /** Rows are produced lazily: two valid rows may already have streamed when the corrupt one fails the query. */
    @Test
    void corruptNodeAfterValidOnesFailsWholeQuery() {
        create(":Player {points:[1,2], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        create(":Player {points:[1,2], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        create(":Player {points:[1,2], assists:[1,2], minutes:[1.0,2.0]}"); // created last: scanned last
        assertThrows(QueryExecutionException.class, () -> db.executeTransactionally(
                "CALL timeseries.snapshot('Player', 1, ['points']) YIELD elementId RETURN elementId", Map.of(), r -> {
                    int seen = 0;
                    while (r.hasNext()) {
                        r.next();
                        seen++;
                    }
                    return seen;
                }));
    }

    @Test
    void streamsWithLimitOverLargeLabel() {
        run("UNWIND range(1, 20000) AS i CREATE (:Player {points:[i,i], assists:[0,0], minutes:[0.0,0.0], "
                + "playedMask:[true,false]})");
        var rows = run("CALL timeseries.snapshot('Player', 1, ['points','assists']) YIELD elementId, values, played "
                + "RETURN elementId, values, played LIMIT 10");
        assertEquals(10, rows.size());
        assertEquals(5, run("CALL timeseries.snapshot('Player', 0, ['points']) YIELD elementId, values, played RETURN * LIMIT 5").size());
        // the database is still usable afterwards: the label scan was closed with the stream
        assertEquals(20000L, run("MATCH (p:Player) RETURN count(p) AS c").get(0).get("c"));
    }

    @Test
    void readmeFormUsesGameIndexFunction() {
        String p = create(":Player {points:[10,20], assists:[1,2], minutes:[1.0,2.0], playedMask:[true,true]}");
        var rows = run("CALL timeseries.snapshot('Player', timeseries.gameIndex('G1'), ['points','assists']) "
                + "YIELD elementId, values, played RETURN elementId, values, played");
        assertEquals(List.of(row(p, List.of(20L, 2L), true)), rows);
    }
}
