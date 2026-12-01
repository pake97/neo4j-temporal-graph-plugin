package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.neo4j.harness.Neo4jBuilders;

/**
 * Runs examples/python against a Harness Bolt endpoint. Opt-in (needs python3 with neo4j + numpy):
 * mvn test -Dtest=PythonExamplesIT -Dpython.examples=true
 */
@EnabledIfSystemProperty(named = "python.examples", matches = "true")
class PythonExamplesIT {

    @Test
    void snapshotAndWindowExamples() throws Exception {
        try (var neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer()
                .withProcedure(TimeSeriesProcedures.class).withFunction(TimeSeriesFunctions.class).build()) {
            var db = neo4j.defaultDatabaseService();
            db.executeTransactionally("CALL timeseries.schema.create('Player','playedMask',['points','assists','rebounds'])");
            db.executeTransactionally("CALL timeseries.game.setup()");
            db.executeTransactionally("UNWIND ['G001','G002','G003','G004'] AS id CALL timeseries.game.register(id) "
                    + "YIELD gameIndex RETURN gameIndex");
            db.executeTransactionally("""
                CREATE (:Player {playerId:'P1', points:[22,0,31,18], assists:[5,0,9,4], rebounds:[8,0,7,11], playedMask:[1,0,1,1]}),
                       (:Player {playerId:'P2', points:[0,25,17,0], assists:[0,8,6,0], rebounds:[0,9,5,0], playedMask:[0,1,1,0]}),
                       (:Player {playerId:'P3', points:[1,2,3,4], assists:[1,2,3,4], rebounds:[1,2,3,4], playedMask:[0,0,0,0]})""");

            String snapshot = runPython("examples/python/snapshot.py", neo4j.boltURI().toString());
            assertTrue(snapshot.contains("X shape (3, 3), mask shape (3,), played 2/3"), snapshot);
            String window = runPython("examples/python/window.py", neo4j.boltURI().toString());
            assertTrue(window.contains("X shape (3, 4, 3), M shape (3, 4), played 5/12"), window);
        }
    }

    static String runPython(String script, String boltUri) throws Exception {
        var pb = new ProcessBuilder("python3", script).redirectErrorStream(true);
        pb.environment().put("NEO4J_URI", boltUri);
        Process p = pb.start();
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "python timed out: " + script);
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        System.out.println(out);
        assertEquals(0, p.exitValue(), out);
        return out;
    }
}
