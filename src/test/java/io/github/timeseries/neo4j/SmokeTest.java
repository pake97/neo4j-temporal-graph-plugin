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

class SmokeTest {

    static Neo4j neo4j;
    static GraphDatabaseService db;

    @BeforeAll
    static void start() {
        neo4j = Neo4jBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withFunction(TimeSeriesFunctions.class)
                .build();
        db = neo4j.defaultDatabaseService();
    }

    @AfterAll
    static void stop() {
        neo4j.close();
    }

    @Test
    void pluginLoadsAndFunctionIsRegistered() {
        assertEquals("dev", db.executeTransactionally("RETURN timeseries.version() AS v", Map.of(),
                r -> r.next().get("v")));
        List<Object> names = db.executeTransactionally(
                "SHOW FUNCTIONS YIELD name WHERE name STARTS WITH 'timeseries.' RETURN name ORDER BY name", Map.of(),
                r -> r.stream().map(m -> m.get("name")).toList());
        assertEquals(List.of("timeseries.at", "timeseries.avg", "timeseries.avgLastN", "timeseries.count",
                "timeseries.gameCount", "timeseries.gameId", "timeseries.gameIndex", "timeseries.lastN", "timeseries.max", "timeseries.min", "timeseries.played", "timeseries.range",
                "timeseries.series", "timeseries.stddev", "timeseries.sum", "timeseries.sumLastN",
                "timeseries.version"), names);
    }

    /** Pins the Java types a plugin sees for list properties written from Cypher. */
    @Test
    void cypherListPropertiesArriveAsPrimitiveArrays() {
        Map<String, Object> types = db.executeTransactionally("""
                CREATE (p:Probe {ints:[22,0,31], floats:[1.5,2.0], bools:[true,false], intMask:[1,0]})
                RETURN p""", Map.of(), r -> {
            var node = (org.neo4j.graphdb.Node) r.next().get("p");
            return Map.of(
                    "ints", node.getProperty("ints").getClass(),
                    "floats", node.getProperty("floats").getClass(),
                    "bools", node.getProperty("bools").getClass(),
                    "intMask", node.getProperty("intMask").getClass());
        });
        assertEquals(long[].class, types.get("ints"));
        assertEquals(double[].class, types.get("floats"));
        assertEquals(boolean[].class, types.get("bools"));
        assertEquals(long[].class, types.get("intMask"));
    }

    /** Nulls are rejected inside array properties - hence the mask. Mixed int/float lists are coerced to double[]. */
    @Test
    void nullsRejectedAndMixedNumericListsCoercedToDouble() {
        assertThrows(QueryExecutionException.class,
                () -> db.executeTransactionally("CREATE (:Probe {xs:[1, null, 3]})"));
        Object mixed = db.executeTransactionally("CREATE (p:Probe {xs:[1, 2.5]}) RETURN p.xs AS xs", Map.of(),
                r -> r.next().get("xs"));
        assertArrayEquals(new double[] {1.0, 2.5}, (double[]) mixed);
    }
}
