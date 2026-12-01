package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Transaction;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

/**
 * Real concurrent transactions. Transaction A writes and keeps its transaction open; transaction B is started on
 * another thread; we wait (by polling SHOW TRANSACTIONS, not sleeping) until B is reported blocked, then commit A.
 * Without the lock-before-read rule B would already have read the old array and its commit would erase A's update.
 */
class ConcurrentWritesTest {

    static Neo4j neo4j;
    static GraphDatabaseService db;
    static final ExecutorService pool = Executors.newFixedThreadPool(8);

    @BeforeAll
    static void start() {
        neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer()
                .withProcedure(TimeSeriesProcedures.class).withFunction(TimeSeriesFunctions.class).build();
        db = neo4j.defaultDatabaseService();
        db.executeTransactionally("CALL timeseries.schema.create('Player','playedMask',['points'])");
    }

    @AfterAll
    static void stop() {
        pool.shutdownNow();
        neo4j.close();
    }

    static String newPlayer(int games) {
        String id = db.executeTransactionally("CREATE (p:Player) RETURN elementId(p) AS id", Map.of(),
                r -> (String) r.next().get("id"));
        db.executeTransactionally("MATCH (p) WHERE elementId(p)=$id CALL timeseries.initialize(p, ['points'], $n) "
                + "YIELD elementId RETURN elementId", Map.of("id", id, "n", games));
        return id;
    }

    static void set(Transaction tx, String id, int game, long value) {
        tx.execute("MATCH (p) WHERE elementId(p)=$id CALL timeseries.setGame(p, $g, {points: $v}) YIELD elementId "
                + "RETURN elementId", Map.of("id", id, "g", game, "v", value)).close();
    }

    static Future<?> setInOwnTx(String id, int game, long value) {
        return pool.submit(() -> {
            try (Transaction tx = db.beginTx()) {
                set(tx, id, game, value);
                tx.commit();
            }
        });
    }

    static long[] points(String id) {
        return db.executeTransactionally("MATCH (p) WHERE elementId(p)=$id RETURN p.points AS v", Map.of("id", id),
                r -> (long[]) r.next().get("v"));
    }

    static boolean valid(String id) {
        return db.executeTransactionally("MATCH (p) WHERE elementId(p)=$id CALL timeseries.validate(p) YIELD valid "
                + "RETURN valid", Map.of("id", id), r -> (Boolean) r.next().get("valid"));
    }

    static void awaitBlockedTransaction() throws InterruptedException {
        awaitBlockedTransaction(db);
    }

    /** Polls SHOW TRANSACTIONS until some transaction reports it is blocked on a lock. */
    static void awaitBlockedTransaction(GraphDatabaseService db) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            long blocked = db.executeTransactionally(
                    "SHOW TRANSACTIONS YIELD status WHERE status STARTS WITH 'Blocked' RETURN count(*) AS c", Map.of(),
                    r -> (Long) r.next().get("c"));
            if (blocked > 0) return;
            Thread.onSpinWait();
        }
        fail("transaction B never blocked on transaction A's lock");
    }

    @Test
    void samePlayerDifferentGamesNoLostUpdate() throws Exception {
        String id = newPlayer(100);
        Future<?> b;
        try (Transaction a = db.beginTx()) {
            set(a, id, 50, 10);            // A holds P's write lock
            b = setInOwnTx(id, 51, 20);    // B must wait for it
            awaitBlockedTransaction();
            a.commit();
        }
        b.get(30, TimeUnit.SECONDS);
        long[] pts = points(id);
        assertEquals(10, pts[50], "A's update lost");
        assertEquals(20, pts[51], "B's update lost");
        assertTrue(valid(id));
    }

    @Test
    void samePlayerSameGameLastCommitWins() throws Exception {
        String id = newPlayer(100);
        Future<?> b;
        try (Transaction a = db.beginTx()) {
            set(a, id, 50, 10);
            b = setInOwnTx(id, 50, 20);
            awaitBlockedTransaction();
            a.commit();
        }
        b.get(30, TimeUnit.SECONDS);
        assertEquals(20, points(id)[50]); // ordering is forced: B commits after A
        assertTrue(valid(id));
    }

    @Test
    void differentPlayersDoNotBlockEachOther() throws Exception {
        String p1 = newPlayer(100), p2 = newPlayer(100);
        try (Transaction a = db.beginTx()) {
            set(a, p1, 50, 10);                                   // A holds P1's lock, uncommitted
            setInOwnTx(p2, 50, 20).get(30, TimeUnit.SECONDS);     // B on P2 completes regardless
            a.commit();
        }
        assertEquals(10, points(p1)[50]);
        assertEquals(20, points(p2)[50]);
    }

    /** Many threads, distinct games, one player, released together: every update must survive. */
    @Test
    void manyWritersOnePlayer() throws Exception {
        int threads = 8, perThread = 25;
        String id = newPlayer(threads * perThread);
        var barrier = new CyclicBarrier(threads);
        var futures = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            futures.add(pool.submit(() -> {
                barrier.await();
                for (int k = 0; k < perThread; k++) {
                    int game = k * threads + thread;
                    try (Transaction tx = db.beginTx()) {
                        set(tx, id, game, game + 1);
                        tx.commit();
                    }
                }
                return null;
            }));
        }
        for (var f : futures) f.get(60, TimeUnit.SECONDS);
        long[] pts = points(id);
        for (int g = 0; g < pts.length; g++) assertEquals(g + 1, pts[g], "lost update at game " + g);
        long count = db.executeTransactionally(
                "MATCH (p) WHERE elementId(p)=$id RETURN timeseries.count(p,'points',0,$n) AS c",
                Map.of("id", id, "n", threads * perThread), r -> (Long) r.next().get("c"));
        assertEquals(threads * perThread, count);
        assertTrue(valid(id));
    }
}
