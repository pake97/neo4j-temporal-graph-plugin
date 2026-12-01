package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.neo4j.graphdb.Entity;

class Neo4jArrayTimeSeriesStoreTest {

    static final TimeSeriesSchema SCHEMA = new TimeSeriesSchema("Player", "playedMask", List.of("points", "minutes"));
    final TimeSeriesStore store = new Neo4jArrayTimeSeriesStore();

    /** Minimal map-backed Entity: only the methods the store uses. */
    static Entity entity(Map<String, Object> props) {
        return (Entity) Proxy.newProxyInstance(Entity.class.getClassLoader(), new Class<?>[] {Entity.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getProperty" -> props.getOrDefault((String) args[0], args.length > 1 ? args[1] : null);
                    case "getElementId" -> "e1";
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    static Entity player(Object points, Object mask) {
        var m = new HashMap<String, Object>();
        m.put("points", points);
        m.put("minutes", new double[TimeSeriesArray.length(points)]);
        m.put("playedMask", mask);
        return entity(m);
    }

    @Test
    void atEveryNumericTypeReturnsLongOrDouble() {
        boolean[] mask = {true, true};
        assertEquals(5L, store.at(player(new long[] {0, 5}, mask), SCHEMA, "points", 1));
        assertEquals(5L, store.at(player(new int[] {0, 5}, mask), SCHEMA, "points", 1));
        assertEquals(5L, store.at(player(new short[] {0, 5}, mask), SCHEMA, "points", 1));
        assertEquals(5L, store.at(player(new byte[] {0, 5}, mask), SCHEMA, "points", 1));
        assertEquals(1.5, store.at(player(new double[] {0, 1.5}, mask), SCHEMA, "points", 1));
        assertEquals(1.5, store.at(player(new float[] {0, 1.5f}, mask), SCHEMA, "points", 1));
    }

    @Test
    void atRespectsMask() {
        var p = player(new long[] {100, 0}, new long[] {0, 1});
        assertNull(store.at(p, SCHEMA, "points", 0));
        assertEquals(0L, store.at(p, SCHEMA, "points", 1));
        assertFalse(store.played(p, SCHEMA, 0));
        assertTrue(store.played(p, SCHEMA, 1));
    }

    @Test
    void seriesAndRangeAreRawAndTyped() {
        var p = player(new int[] {10, 999, 30}, new boolean[] {true, false, true});
        assertArrayEquals(new int[] {10, 999, 30}, (int[]) store.series(p, SCHEMA, "points"));
        assertArrayEquals(new int[] {999, 30}, (int[]) store.range(p, SCHEMA, "points", 1, 3));
        assertArrayEquals(new int[] {}, (int[]) store.range(p, SCHEMA, "points", 2, 2));
        assertArrayEquals(new double[] {0, 0}, (double[]) store.range(p, SCHEMA, "minutes", 0, 2));
    }

    @Test
    void argumentErrors() {
        var p = player(new long[] {1, 2, 3, 4}, new boolean[4]);
        assertMsg(IllegalArgumentException.class, "Game index 4 is outside time-series length 4",
                () -> store.at(p, SCHEMA, "points", 4));
        assertMsg(IllegalArgumentException.class, "Game index -1 must be non-negative",
                () -> store.played(p, SCHEMA, -1));
        assertMsg(IllegalArgumentException.class, "Unknown time-series property 'height' for schema 'Player'",
                () -> store.series(p, SCHEMA, "height"));
        assertMsg(IllegalArgumentException.class, "Unknown time-series property 'playedMask' for schema 'Player'",
                () -> store.series(p, SCHEMA, "playedMask"));
        assertMsg(IllegalArgumentException.class, "Range start -1 must be non-negative",
                () -> store.range(p, SCHEMA, "points", -1, 2));
        assertMsg(IllegalArgumentException.class, "Invalid range [3, 2): end is before start",
                () -> store.range(p, SCHEMA, "points", 3, 2));
        assertMsg(IllegalArgumentException.class, "Range end 5 is outside time-series length 4",
                () -> store.range(p, SCHEMA, "points", 0, 5));
    }

    @Test
    void corruptionErrors() {
        assertMsg(IllegalStateException.class, "Mask 'playedMask' has invalid value 2 at index 1; expected 0 or 1",
                () -> store.played(player(new long[3], new long[] {1, 2, 1}), SCHEMA, 1));
        assertMsg(IllegalStateException.class, "Property 'points' has length 4 but mask 'playedMask' has length 5",
                () -> store.at(player(new long[4], new boolean[5]), SCHEMA, "points", 0));
        assertMsg(IllegalStateException.class, "Missing mask property 'playedMask'",
                () -> store.played(entity(Map.of("points", new long[1])), SCHEMA, 0));
        assertMsg(IllegalStateException.class, "Missing time-series property 'minutes'",
                () -> store.at(entity(Map.of("playedMask", new boolean[1])), SCHEMA, "minutes", 0));
        assertMsg(IllegalStateException.class, "Mask 'playedMask' has unsupported type double[]",
                () -> store.played(player(new long[1], new double[1]), SCHEMA, 0));
        assertMsg(IllegalStateException.class, "Property 'points' has unsupported type String[]",
                () -> store.series(player(new String[1], new boolean[1]), SCHEMA, "points"));
    }

    static void assertMsg(Class<? extends RuntimeException> type, String fragment, Runnable r) {
        var e = assertThrows(type, r::run);
        assertTrue(e.getMessage().contains(fragment), e.getMessage());
    }
}
