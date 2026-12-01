package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class TimeSeriesArrayTest {

    @Test
    void readNumericEveryPrimitiveType() {
        assertEquals(7L, TimeSeriesArray.readNumeric(new long[] {0, 7}, 1));
        assertEquals(7L, TimeSeriesArray.readNumeric(new int[] {0, 7}, 1));
        assertEquals(7L, TimeSeriesArray.readNumeric(new short[] {0, 7}, 1));
        assertEquals(7L, TimeSeriesArray.readNumeric(new byte[] {0, 7}, 1));
        assertEquals(0.5, TimeSeriesArray.readNumeric(new double[] {0, 0.5}, 1));
        assertEquals(0.5, TimeSeriesArray.readNumeric(new float[] {0, 0.5f}, 1));
        assertEquals((double) 0.1f, TimeSeriesArray.readNumeric(new float[] {0.1f}, 0)); // float widening is exact-binary
        assertEquals(0L, TimeSeriesArray.readNumeric(new long[] {0}, 0));
    }

    @Test
    void readMask() {
        assertTrue(TimeSeriesArray.readMask(new boolean[] {false, true}, 1));
        assertFalse(TimeSeriesArray.readMask(new boolean[] {false, true}, 0));
        assertTrue(TimeSeriesArray.readMask(new long[] {0, 1}, 1));
        assertFalse(TimeSeriesArray.readMask(new byte[] {0, 1}, 0));
        assertTrue(TimeSeriesArray.readMask(new int[] {1}, 0));
        var e = assertThrows(IllegalStateException.class, () -> TimeSeriesArray.readMask(new long[] {1, 2}, 1));
        assertEquals("invalid value 2 at index 1; expected 0 or 1", e.getMessage());
    }

    @Test
    void copyRangeKeepsPrimitiveType() {
        assertArrayEquals(new long[] {20, 30}, (long[]) TimeSeriesArray.copyRange(new long[] {10, 20, 30, 40}, 1, 3));
        assertArrayEquals(new int[] {20, 30}, (int[]) TimeSeriesArray.copyRange(new int[] {10, 20, 30, 40}, 1, 3));
        assertArrayEquals(new short[] {20}, (short[]) TimeSeriesArray.copyRange(new short[] {10, 20}, 1, 2));
        assertArrayEquals(new byte[] {}, (byte[]) TimeSeriesArray.copyRange(new byte[] {10, 20}, 1, 1));
        assertArrayEquals(new double[] {2.5}, (double[]) TimeSeriesArray.copyRange(new double[] {1, 2.5}, 1, 2));
        assertArrayEquals(new float[] {1f, 2.5f}, (float[]) TimeSeriesArray.copyRange(new float[] {1, 2.5f}, 0, 2));
    }

    @Test
    void toCypherListWidensOnlyBytes() {
        assertArrayEquals(new long[] {1, -2}, (long[]) TimeSeriesArray.toCypherList(new byte[] {1, -2}));
        int[] ints = {1, 2};
        assertSame(ints, TimeSeriesArray.toCypherList(ints));
    }
}
