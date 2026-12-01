package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.QueryExecutionException;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

class AggregationFunctionsTest {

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

    static Map<String, Object> eval(String props, String returns) {
        return run("CREATE (p:Player " + props + ") RETURN " + returns).get(0);
    }

    static String error(String props, String expr) {
        return assertThrows(QueryExecutionException.class, () -> eval(props, expr + " AS v")).getMessage();
    }

    // spec example: points [0,5,0,10], mask [1,0,1,1]
    static final String P = "{points:[0,5,0,10], minutes:[1.5,99.0,2.5,3.0], playedMask:[1,0,1,1]}";

    @Test
    void rangeAggregationsIntegerAndFloat() {
        var r = eval(P, """
                timeseries.count(p,'points',0,4) AS count, timeseries.sum(p,'points',0,4) AS sum,
                timeseries.avg(p,'points',0,4) AS avg, timeseries.min(p,'points',0,4) AS min,
                timeseries.max(p,'points',0,4) AS max, timeseries.stddev(p,'points',0,4) AS sd,
                timeseries.sum(p,'minutes',0,4) AS fsum, timeseries.max(p,'minutes',0,4) AS fmax,
                timeseries.sum(p,'points',1,2) AS maskedOnly, timeseries.avg(p,'points',1,2) AS avgNone,
                timeseries.sum(p,'minutes',2,2) AS emptyF, timeseries.min(p,'points',2,2) AS minEmpty""");
        assertEquals(3L, r.get("count"));
        assertEquals(10L, r.get("sum"));
        assertEquals(10.0 / 3, r.get("avg"));
        assertEquals(0L, r.get("min"));
        assertEquals(10L, r.get("max"));
        assertEquals(Math.sqrt(200.0 / 9), (double) r.get("sd"), 1e-12);
        assertEquals(7.0, r.get("fsum"));
        assertEquals(3.0, r.get("fmax"));
        assertEquals(0L, r.get("maskedOnly"));
        assertNull(r.get("avgNone"));
        assertEquals(0.0, r.get("emptyF"));
        assertNull(r.get("minEmpty"));
    }

    @Test
    void stddevIsPopulation() {
        var r = eval("{points:[2,4,4,4,5,5,7,9], minutes:[0.0,0,0,0,0,0,0,0], playedMask:[1,1,1,1,1,1,1,1]}",
                "timeseries.stddev(p,'points',0,8) AS sd, timeseries.stddev(p,'points',3,4) AS one");
        assertEquals(2.0, r.get("sd"));
        assertEquals(0.0, r.get("one"));
    }

    @Test
    void returnTypesSeenByCypher() {
        var r = eval(P, """
                valueType(timeseries.count(p,'minutes',0,4)) AS countF,
                valueType(timeseries.sum(p,'points',0,4)) AS sumI, valueType(timeseries.sum(p,'minutes',0,4)) AS sumF,
                valueType(timeseries.avg(p,'points',0,4)) AS avgI,
                valueType(timeseries.min(p,'points',0,4)) AS minI, valueType(timeseries.max(p,'minutes',0,4)) AS maxF,
                valueType(timeseries.stddev(p,'points',0,4)) AS sdI,
                valueType(timeseries.lastN(p,'points',2)) AS lastI, valueType(timeseries.lastN(p,'minutes',2)) AS lastF,
                valueType(timeseries.avgLastN(p,'points',2)) AS avgLastI,
                valueType(timeseries.sumLastN(p,'points',2)) AS sumLastI,
                valueType(timeseries.sumLastN(p,'minutes',2)) AS sumLastF""");
        assertEquals("INTEGER NOT NULL", r.get("countF"));
        assertEquals("INTEGER NOT NULL", r.get("sumI"));
        assertEquals("FLOAT NOT NULL", r.get("sumF"));
        assertEquals("FLOAT NOT NULL", r.get("avgI"));
        assertEquals("INTEGER NOT NULL", r.get("minI"));
        assertEquals("FLOAT NOT NULL", r.get("maxF"));
        assertEquals("FLOAT NOT NULL", r.get("sdI"));
        assertEquals("LIST<INTEGER NOT NULL> NOT NULL", r.get("lastI"));
        assertEquals("LIST<FLOAT NOT NULL> NOT NULL", r.get("lastF"));
        assertEquals("FLOAT NOT NULL", r.get("avgLastI"));
        assertEquals("INTEGER NOT NULL", r.get("sumLastI"));
        assertEquals("FLOAT NOT NULL", r.get("sumLastF"));
    }

    @Test
    void lastNFamily() {
        var r = eval("{points:[5,100,8,200,9], minutes:[1.0,2.0,3.0,4.0,5.5], playedMask:[true,false,true,false,true]}",
                """
                timeseries.lastN(p,'points',2) AS last2, timeseries.lastN(p,'points',0) AS last0,
                timeseries.lastN(p,'points',10) AS lastAll, timeseries.lastN(p,'minutes',2) AS lastF,
                timeseries.avgLastN(p,'points',2) AS avg2, timeseries.sumLastN(p,'points',2) AS sum2,
                timeseries.avgLastN(p,'points',0) AS avg0, timeseries.sumLastN(p,'minutes',0) AS sum0F""");
        assertEquals(List.of(8L, 9L), ReadFunctionsTest.list(r.get("last2")));
        assertEquals(List.of(), ReadFunctionsTest.list(r.get("last0")));
        assertEquals(List.of(5L, 8L, 9L), ReadFunctionsTest.list(r.get("lastAll")));
        assertEquals(List.of(3.0, 5.5), ReadFunctionsTest.list(r.get("lastF")));
        assertEquals(8.5, r.get("avg2"));
        assertEquals(17L, r.get("sum2"));
        assertNull(r.get("avg0"));
        assertEquals(0.0, r.get("sum0F"));
    }

    @Test
    void readmeExample() {
        // Alice from the spec: last two played games are 31 and 18
        var r = eval("{points:[22,0,31,18], minutes:[1.0,0.0,1.0,1.0], playedMask:[1,0,1,1]}",
                "timeseries.avgLastN(p,'points',2) AS v");
        assertEquals(24.5, r.get("v"));
    }

    @Test
    void errors() {
        assertTrue(error(P, "timeseries.sum(p,'height',0,4)")
                .contains("Unknown time-series property 'height' for schema 'Player'"));
        assertTrue(error("{points:[1], playedMask:[true]}", "timeseries.avg(p,'minutes',0,1)")
                .contains("Missing time-series property 'minutes'"));
        assertTrue(error("{points:[1,2], minutes:[1.0,2.0,3.0], playedMask:[1,1,1]}", "timeseries.max(p,'points',0,1)")
                .contains("Property 'points' has length 2 but mask 'playedMask' has length 3"));
        assertTrue(error("{points:[1,2], minutes:[1.0,2.0], playedMask:[1,5]}", "timeseries.count(p,'points',0,2)")
                .contains("Mask 'playedMask' has invalid value 5 at index 1; expected 0 or 1"));
        assertTrue(error(P, "timeseries.min(p,'points',-1,2)").contains("Range start -1 must be non-negative"));
        assertTrue(error(P, "timeseries.stddev(p,'points',0,5)").contains("Range end 5 is outside time-series length 4"));
        assertTrue(error(P, "timeseries.sum(p,'points',3,1)").contains("Invalid range [3, 1): end is before start"));
        assertTrue(error(P, "timeseries.lastN(p,'points',-1)").contains("n must be non-negative, got -1"));
        assertTrue(error(P, "timeseries.avgLastN(p,'points',null)").contains("n cannot be null"));
        assertTrue(error(P, "timeseries.sum(p,'points',0,9223372036854775807)").contains("outside time-series length"));
        assertTrue(error("{points:[9223372036854775807,1], minutes:[1.0,1.0], playedMask:[1,1]}",
                "timeseries.sum(p,'points',0,2)").contains("Integer overflow summing 'points'"));

        String none = assertThrows(QueryExecutionException.class,
                () -> run("CREATE (p:Person {points:[1]}) RETURN timeseries.sum(p,'points',0,1)")).getMessage();
        assertTrue(none.contains("No time-series schema registered for entity with labels [Person]"), none);
        String multi = assertThrows(QueryExecutionException.class,
                () -> run("CREATE (p:Player:Athlete) RETURN timeseries.avgLastN(p,'points',2)")).getMessage();
        assertTrue(multi.contains("Entity matches multiple time-series schemas: Athlete, Player"), multi);
    }

    @Test
    void graphQueryFilter() {
        run("""
            CREATE (t:Team {name:'Hawks'}),
                   (:Player {playerId:'hot', points:[25,30,0], minutes:[1.0,1.0,1.0], playedMask:[1,1,0]})-[:PLAYS_FOR]->(t),
                   (:Player {playerId:'cold', points:[5,40,10], minutes:[1.0,1.0,1.0], playedMask:[1,0,1]})-[:PLAYS_FOR]->(t)""");
        var ids = run("""
            MATCH (p:Player)-[:PLAYS_FOR]->(t:Team {name:'Hawks'})
            WHERE timeseries.avgLastN(p,'points',5) > 20
            RETURN p.playerId AS id""");
        assertEquals(List.of(Map.of("id", "hot")), ids);
    }
}
