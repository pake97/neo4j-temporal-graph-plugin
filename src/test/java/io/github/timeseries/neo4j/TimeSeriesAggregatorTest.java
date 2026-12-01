package io.github.timeseries.neo4j;

import static io.github.timeseries.neo4j.TimeSeriesAggregator.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.timeseries.neo4j.TimeSeriesStore.Series;
import org.junit.jupiter.api.Test;

class TimeSeriesAggregatorTest {

    static Series s(Object values, Object mask) {
        return new Series("points", values, "playedMask", mask, "e1");
    }

    static boolean[] all(int n) {
        var m = new boolean[n];
        java.util.Arrays.fill(m, true);
        return m;
    }

    static final Series SPEC = s(new long[] {0, 5, 0, 10}, new long[] {1, 0, 1, 1});

    @Test
    void specExampleMaskedIgnoredZeroCounted() {
        assertEquals(3, count(SPEC, 0, 4));
        assertEquals(10L, sum(SPEC, 0, 4));
        assertEquals(10.0 / 3, avg(SPEC, 0, 4));
        assertEquals(0L, min(SPEC, 0, 4));
        assertEquals(10L, max(SPEC, 0, 4));
    }

    @Test
    void floating() {
        var f = s(new double[] {1.5, 100.0, 2.5}, new boolean[] {true, false, true});
        assertEquals(2, count(f, 0, 3));
        assertEquals(4.0, sum(f, 0, 3));
        assertEquals(2.0, avg(f, 0, 3));
        assertEquals(1.5, min(f, 0, 3));
        assertEquals(2.5, max(f, 0, 3));
        assertEquals(0.5, stddev(f, 0, 3));
        var fl = s(new float[] {1.5f, 2.5f}, all(2)); // float widened to double
        assertEquals(4.0, sum(fl, 0, 2));
        assertEquals(2.5, max(fl, 0, 2));
    }

    @Test
    void everyIntegralTypeAggregatesAsLong() {
        for (Object v : new Object[] {new int[] {3, -1}, new short[] {3, -1}, new byte[] {3, -1}}) {
            var x = s(v, all(2));
            assertEquals(2L, sum(x, 0, 2));
            assertEquals(-1L, min(x, 0, 2));
            assertEquals(3L, max(x, 0, 2));
            assertEquals(1.0, avg(x, 0, 2));
        }
    }

    @Test
    void minMaxNegativeZeroAndMaskedExtremes() {
        var x = s(new long[] {-1000, -3, 0, 7, 1000}, new boolean[] {false, true, true, true, false});
        assertEquals(-3L, min(x, 0, 5));
        assertEquals(7L, max(x, 0, 5));
        var neg = s(new double[] {-2.5, -0.5}, all(2));
        assertEquals(-2.5, min(neg, 0, 2));
        assertEquals(-0.5, max(neg, 0, 2));
        var zero = s(new long[] {0}, all(1));
        assertEquals(0L, min(zero, 0, 1));
        assertEquals(0L, max(zero, 0, 1));
    }

    @Test
    void emptyRangeAndNoPlayedGamesAgree() {
        var ints = s(new long[] {5, 6}, new boolean[] {false, false});
        var dbls = s(new double[] {5, 6}, new boolean[] {true, true});
        for (int[] r : new int[][] {{0, 2}, {1, 1}}) { // no played games, then empty range
            assertEquals(0, count(ints, r[0], r[1]));
            assertEquals(0L, sum(ints, r[0], r[1]));
            assertNull(avg(ints, r[0], r[1]));
            assertNull(min(ints, r[0], r[1]));
            assertNull(max(ints, r[0], r[1]));
            assertNull(stddev(ints, r[0], r[1]));
        }
        assertEquals(0.0, sum(dbls, 1, 1));
        assertNull(min(dbls, 1, 1));
    }

    @Test
    void populationStddev() {
        var x = s(new long[] {2, 4, 4, 4, 5, 5, 7, 9}, all(8));
        assertEquals(2.0, stddev(x, 0, 8));
        assertEquals(0.0, stddev(s(new long[] {42}, all(1)), 0, 1));
        assertNull(stddev(s(new long[] {42}, new boolean[1]), 0, 1));
        // Welford stays accurate where sum(x^2)/n - mean^2 cancels catastrophically
        var big = s(new double[] {1e9 + 4, 1e9 + 7, 1e9 + 13, 1e9 + 16}, all(4));
        assertEquals(Math.sqrt(22.5), stddev(big, 0, 4), 1e-9);
    }

    @Test
    void onlyInspectsHalfOpenRange() {
        var x = s(new long[] {100, 1, 2, 3, 100}, all(5));
        assertEquals(6L, sum(x, 1, 4));
        assertEquals(3, count(x, 1, 4));
        assertEquals(1L, min(x, 1, 4));
        assertEquals(3L, max(x, 1, 4));
        assertEquals(2.0, avg(x, 1, 4));
    }

    @Test
    void sumOverflowThrows() {
        var x = s(new long[] {Long.MAX_VALUE, 1}, all(2));
        var e = assertThrows(ArithmeticException.class, () -> sum(x, 0, 2));
        assertTrue(e.getMessage().contains("Integer overflow summing 'points' (entity e1)"), e.getMessage());
        assertEquals((double) Long.MAX_VALUE, avg(s(new long[] {Long.MAX_VALUE, Long.MAX_VALUE}, all(2)), 0, 2));
    }

    @Test
    void lastNFamily() {
        var x = s(new long[] {5, 100, 8, 200, 9}, new long[] {1, 0, 1, 0, 1});
        assertArrayEquals(new long[] {8, 9}, (long[]) lastN(x, 2));
        assertArrayEquals(new long[] {9}, (long[]) lastN(x, 1));
        assertArrayEquals(new long[] {}, (long[]) lastN(x, 0));
        assertArrayEquals(new long[] {5, 8, 9}, (long[]) lastN(x, 10));
        assertEquals(8.5, avgLastN(x, 2));
        assertEquals(17L, sumLastN(x, 2));
        assertEquals(22L, sumLastN(x, 99));
        assertEquals(22.0 / 3, avgLastN(x, 99));
        assertNull(avgLastN(x, 0));
        assertEquals(0L, sumLastN(x, 0));

        var zeros = s(new int[] {0, 7, 0}, new boolean[] {true, false, true});
        assertArrayEquals(new long[] {0, 0}, (long[]) lastN(zeros, 2));
        assertEquals(0.0, avgLastN(zeros, 2));

        var f = s(new float[] {1.5f, 9f, 2.5f}, new boolean[] {true, false, true});
        assertArrayEquals(new double[] {1.5, 2.5}, (double[]) lastN(f, 5));
        assertEquals(2.0, avgLastN(f, 2));
        assertEquals(4.0, sumLastN(f, 2));

        var never = s(new double[] {1, 2}, new boolean[2]);
        assertArrayEquals(new double[] {}, (double[]) lastN(never, 3));
        assertNull(avgLastN(never, 3));
        assertEquals(0.0, sumLastN(never, 3));
        assertEquals(0L, sumLastN(s(new long[] {1, 2}, new boolean[2]), 3));

        assertEquals("n must be non-negative, got -1",
                assertThrows(IllegalArgumentException.class, () -> lastN(x, -1)).getMessage());
    }

    /** The backward scan stops after n observations: a corrupt mask value before the window is never read. */
    @Test
    void lastNScansOnlyTheTail() {
        var x = s(new long[] {1, 2, 3}, new long[] {7, 1, 1});
        assertEquals(1, lastNStart(x, 2));
        assertEquals(5L, sumLastN(x, 2));
        var e = assertThrows(IllegalStateException.class, () -> sumLastN(x, 3));
        assertEquals("Mask 'playedMask' has invalid value 7 at index 0; expected 0 or 1 (entity e1)", e.getMessage());
    }
}
