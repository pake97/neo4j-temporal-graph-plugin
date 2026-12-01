package io.github.timeseries.neo4j;

import static io.github.timeseries.neo4j.TimeSeriesArray.copyAndSet;
import static io.github.timeseries.neo4j.TimeSeriesArray.copyAndSetMask;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class TimeSeriesArrayMutationTest {

    static String reject(Object array, Object value) {
        return assertThrows(IllegalArgumentException.class, () -> copyAndSet(array, 0, value)).getMessage();
    }

    @Test
    void preservesTypeAndNeverMutatesOriginal() {
        long[] longs = {1, 2};
        assertArrayEquals(new long[] {1, -7}, (long[]) copyAndSet(longs, 1, -7L));
        assertArrayEquals(new long[] {1, 2}, longs);
        assertArrayEquals(new int[] {0, 31}, (int[]) copyAndSet(new int[2], 1, 31L));
        assertArrayEquals(new short[] {0, 0}, (short[]) copyAndSet(new short[] {0, 5}, 1, 0L));
        assertArrayEquals(new byte[] {-128}, (byte[]) copyAndSet(new byte[1], 0, -128L));
        assertArrayEquals(new double[] {2.5}, (double[]) copyAndSet(new double[1], 0, 2.5));
        assertArrayEquals(new double[] {3.0}, (double[]) copyAndSet(new double[1], 0, 3L)); // integer widened
        assertArrayEquals(new float[] {2.5f}, (float[]) copyAndSet(new float[1], 0, 2.5));
        assertArrayEquals(new float[] {0.1f}, (float[]) copyAndSet(new float[1], 0, 0.1)); // rounded to nearest float
        assertArrayEquals(new long[] {7}, (long[]) copyAndSet(new long[1], 0, 7)); // Integer input (Java callers)
    }

    @Test
    void strictCoercion() {
        assertEquals("FLOAT value 31.5 cannot be stored in integer array long[]", reject(new long[1], 31.5));
        assertEquals("FLOAT value 31.0 cannot be stored in integer array long[]", reject(new long[1], 31.0));
        assertEquals("value 2147483648 is outside the range of int[]", reject(new int[1], 2147483648L));
        assertEquals("value 40000 is outside the range of short[]", reject(new short[1], 40000L));
        assertEquals("value 128 is outside the range of byte[]", reject(new byte[1], 128L));
        assertEquals("INTEGER value 9007199254740993 cannot be represented exactly in double[]",
                reject(new double[1], 9007199254740993L));
        assertEquals("INTEGER value 16777217 cannot be represented exactly in float[]", reject(new float[1], 16777217L));
        assertEquals("value 1.0E300 is outside the range of float[]", reject(new float[1], 1e300));
        assertEquals("value NaN is not finite", reject(new double[1], Double.NaN));
        assertEquals("value Infinity is not finite", reject(new double[1], Double.POSITIVE_INFINITY));
        assertEquals("expected an INTEGER or FLOAT but got String", reject(new long[1], "31"));
        assertEquals("expected an INTEGER or FLOAT but got Boolean", reject(new double[1], true));
        assertArrayEquals(new double[] {9007199254740992.0}, (double[]) copyAndSet(new double[1], 0, 9007199254740992L));
    }

    @Test
    void maskPreservesRepresentation() {
        boolean[] b = {false, false};
        assertArrayEquals(new boolean[] {false, true}, (boolean[]) copyAndSetMask(b, 1, true));
        assertArrayEquals(new boolean[] {false, false}, b);
        assertArrayEquals(new long[] {1, 0}, (long[]) copyAndSetMask(new long[] {1, 1}, 1, false));
        assertArrayEquals(new int[] {1}, (int[]) copyAndSetMask(new int[1], 0, true));
        assertArrayEquals(new short[] {1}, (short[]) copyAndSetMask(new short[1], 0, true));
        assertArrayEquals(new byte[] {0}, (byte[]) copyAndSetMask(new byte[] {1}, 0, false));
    }
}
