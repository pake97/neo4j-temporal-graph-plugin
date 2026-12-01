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

class SchemaValidationProceduresTest {

    static Neo4j neo4j;
    static GraphDatabaseService db;

    @BeforeAll
    static void start() {
        neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer()
                .withProcedure(TimeSeriesProcedures.class).build();
        db = neo4j.defaultDatabaseService();
    }

    @AfterAll
    static void stop() {
        neo4j.close();
    }

    /** Fresh graph and no constraint, so every test exercises lazy constraint creation. */
    @BeforeEach
    void reset() {
        db.executeTransactionally("MATCH (n) DETACH DELETE n");
        db.executeTransactionally("DROP CONSTRAINT timeseries_schema_label IF EXISTS");
    }

    static List<Map<String, Object>> rows(String cypher, Map<String, Object> params) {
        return db.executeTransactionally(cypher, params, r -> r.stream().toList());
    }

    static List<Map<String, Object>> rows(String cypher) {
        return rows(cypher, Map.of());
    }

    static String error(String cypher) {
        return assertThrows(QueryExecutionException.class, () -> rows(cypher)).getMessage();
    }

    static final String CREATE_PLAYER =
            "CALL timeseries.schema.create('Player','playedMask',['points','assists','rebounds'])";

    static long schemaNodes() {
        return (long) rows("MATCH (s:_TimeSeriesSchema) RETURN count(s) AS c").get(0).get("c");
    }

    // ---------- schema ----------

    @Test
    void createAndGet() {
        var created = rows(CREATE_PLAYER + " YIELD label, maskProperty, statistics RETURN *");
        var expected = Map.<String, Object>of("label", "Player", "maskProperty", "playedMask", "statistics",
                List.of("points", "assists", "rebounds"));
        assertEquals(List.of(expected), created);
        assertEquals(List.of(expected), rows("CALL timeseries.schema.get('Player')"));
        assertEquals(List.of(), rows("CALL timeseries.schema.get('Team')"));
        assertEquals(1, rows("SHOW CONSTRAINTS YIELD name WHERE name = 'timeseries_schema_label' RETURN name")
                .size());
    }

    @Test
    void getWithoutArgumentListsAll() {
        rows(CREATE_PLAYER);
        rows("CALL timeseries.schema.create('Team','active',['wins'])");
        assertEquals(List.of("Player", "Team"),
                rows("CALL timeseries.schema.get() YIELD label RETURN label ORDER BY label").stream()
                        .map(r -> r.get("label")).toList());
    }

    @Test
    void identicalCreateIsIdempotent() {
        rows(CREATE_PLAYER);
        rows(CREATE_PLAYER);
        assertEquals(1, schemaNodes());
    }

    @Test
    void conflictingCreateFailsAndKeepsOriginal() {
        rows(CREATE_PLAYER);
        assertTrue(error("CALL timeseries.schema.create('Player','playedMask',['points'])")
                .contains("A different time-series schema already exists for label 'Player'"));
        // different order of the same statistics is a different feature layout -> also a conflict
        assertTrue(error("CALL timeseries.schema.create('Player','playedMask',['assists','points','rebounds'])")
                .contains("already exists"));
        assertEquals(1, schemaNodes());
        assertEquals(List.of("points", "assists", "rebounds"),
                rows("CALL timeseries.schema.get('Player')").get(0).get("statistics"));
    }

    @Test
    void invalidCreateArguments() {
        assertTrue(error("CALL timeseries.schema.create('Player','m',['a','a'])").contains("Duplicate statistic 'a'"));
        assertTrue(error("CALL timeseries.schema.create('Player','m',['a','m'])").contains("must not also be"));
        assertTrue(error("CALL timeseries.schema.create('Player','m',[])").contains("at least one"));
        assertTrue(error("CALL timeseries.schema.create('','m',['a'])").contains("label must be"));
        assertTrue(error("CALL timeseries.schema.create('Player',null,['a'])").contains("maskProperty must be"));
        assertTrue(error("CALL timeseries.schema.create('Player','m',['a',null])").contains("statistic name"));
        assertEquals(0, schemaNodes());
    }

    @Test
    void duplicateMetadataNodesAreImpossible() {
        rows(CREATE_PLAYER);
        assertTrue(error("CREATE (:_TimeSeriesSchema {label:'Player', maskProperty:'x', statistics:['y']})")
                .contains("already exists"));
        assertEquals(1, schemaNodes());
    }

    @Test
    void dropDeletesOnlyMetadata() {
        rows(CREATE_PLAYER);
        rows("CREATE (:Player {playerId:'P1', points:[1], assists:[2], rebounds:[3], playedMask:[true]})");
        assertEquals(List.of(Map.of("label", "Player", "dropped", true)), rows("CALL timeseries.schema.drop('Player')"));
        assertEquals(0, schemaNodes());
        var p = rows("MATCH (p:Player) RETURN p.points AS pts, p.playedMask AS m, p.playerId AS id").get(0);
        assertArrayEquals(new long[] {1}, (long[]) p.get("pts"));
        assertArrayEquals(new boolean[] {true}, (boolean[]) p.get("m"));
        assertEquals("P1", p.get("id"));
    }

    @Test
    void dropNonexistentIsIdempotent() {
        assertEquals(List.of(Map.of("label", "Nope", "dropped", false)), rows("CALL timeseries.schema.drop('Nope')"));
    }

    @Test
    void corruptedMetadataIsAnError() {
        rows("CREATE (:_TimeSeriesSchema {label:'Player', maskProperty:'m', statistics:'notAList'})");
        String msg = error("CALL timeseries.schema.get('Player')");
        assertTrue(msg.contains("Corrupted time-series schema metadata"), msg);
    }

    // ---------- validate ----------

    static Map<String, Object> validate(String nodeProps) {
        return rows("CREATE (p:Player " + nodeProps + ") WITH p CALL timeseries.validate(p) YIELD valid, errors "
                + "RETURN valid, errors").get(0);
    }

    @Test
    void validateValidAndZero() {
        rows(CREATE_PLAYER);
        assertEquals(Map.of("valid", true, "errors", List.of()),
                validate("{points:[10,20], assists:[1,2], rebounds:[3,4], playedMask:[true,true]}"));
        assertEquals(Map.of("valid", true, "errors", List.of()),
                validate("{points:[0], assists:[0], rebounds:[0], playedMask:[true]}"));
        // mixed long[]/double[] and a legacy 0/1 integer mask
        assertEquals(Map.of("valid", true, "errors", List.of()),
                validate("{points:[1,2,3], assists:[0.5,1.5,2.0], rebounds:[1,1,1], playedMask:[1,0,1]}"));
    }

    @Test
    void validateReportsAllProblems() {
        rows(CREATE_PLAYER);
        var r = validate("{points:[1,2,3], assists:'x', playedMask:[1,2]}");
        assertEquals(false, r.get("valid"));
        assertEquals(List.of(
                "Mask 'playedMask' has invalid value 2 at index 1; expected 0 or 1",
                "Property 'points' has length 3 but mask 'playedMask' has length 2",
                "Property 'assists' has unsupported type String; expected a numeric array",
                "Missing time-series property 'rebounds'"), r.get("errors"));
        assertEquals(List.of("Missing mask property 'playedMask'",
                "Property 'assists' has unsupported type String[]; expected a numeric array"),
                validate("{points:[1], assists:['a'], rebounds:[1]}").get("errors"));
    }

    @Test
    void validateNoSchemaAndMultipleSchemas() {
        assertEquals(Map.of("valid", false, "errors", List.of("No time-series schema registered for entity with labels [Player]")),
                validate("{points:[1], playedMask:[true]}"));
        rows(CREATE_PLAYER);
        rows("CALL timeseries.schema.create('Athlete','m',['x'])");
        var r = rows("CREATE (p:Player:Athlete) WITH p CALL timeseries.validate(p) YIELD valid, errors "
                + "RETURN valid, errors").get(0);
        assertEquals(Map.of("valid", false,
                "errors", List.of("Entity matches multiple time-series schemas: Athlete, Player")), r);
    }

    @Test
    void validateUsesTheOnlyRegisteredLabel() {
        rows(CREATE_PLAYER);
        var r = rows("CREATE (p:Player:Athlete {points:[1], assists:[1], rebounds:[1], playedMask:[false]}) "
                + "WITH p CALL timeseries.validate(p) YIELD valid RETURN valid").get(0);
        assertEquals(true, r.get("valid"));
    }

    // ---------- validateLabel ----------

    @Test
    void validateLabelOneRowPerNode() {
        rows(CREATE_PLAYER);
        Map<String, Object> ids = rows("""
                CREATE (ok:Player {points:[1,2], assists:[1,2], rebounds:[1,2], playedMask:[true,false]}),
                       (missing:Player {points:[1,2], assists:[1,2], playedMask:[true,false]}),
                       (wrongLen:Player {points:[1], assists:[1,2], rebounds:[1,2], playedMask:[true,false]}),
                       (:Team {points:[1]})
                RETURN elementId(ok) AS ok, elementId(missing) AS missing, elementId(wrongLen) AS wrongLen
                """).get(0);
        Map<Object, Map<String, Object>> byId = rows("CALL timeseries.validateLabel('Player')").stream()
                .collect(Collectors.toMap(r -> r.get("elementId"), Function.identity()));
        assertEquals(3, byId.size());
        assertEquals(Map.of("elementId", ids.get("ok"), "valid", true, "errors", List.of()), byId.get(ids.get("ok")));
        assertEquals(List.of("Missing time-series property 'rebounds'"), byId.get(ids.get("missing")).get("errors"));
        assertEquals(List.of("Property 'points' has length 1 but mask 'playedMask' has length 2"),
                byId.get(ids.get("wrongLen")).get("errors"));
        assertEquals(false, byId.get(ids.get("wrongLen")).get("valid"));
    }

    @Test
    void validateLabelRequiresSchema() {
        assertTrue(error("CALL timeseries.validateLabel('Player')")
                .contains("No time-series schema registered for label 'Player'"));
    }

    /** The procedure returns a lazy stream over findNodes; this only checks LIMIT works on a large label. */
    @Test
    void validateLabelStreams() {
        rows(CREATE_PLAYER);
        rows("UNWIND range(1, 20000) AS i CREATE (:Player {points:[i], assists:[i], rebounds:[i], playedMask:[true]})");
        assertEquals(5, rows("CALL timeseries.validateLabel('Player') YIELD valid RETURN valid LIMIT 5").size());
    }
}
