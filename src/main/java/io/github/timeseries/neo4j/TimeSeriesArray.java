package io.github.timeseries.neo4j;

import java.util.Arrays;

/**
 * Primitive-array helpers. Neo4j hands plugins primitive arrays (long[] for Cypher integer lists, double[] for
 * float lists, boolean[] for boolean lists); we keep them primitive instead of boxing to lists.
 */
final class TimeSeriesArray {

    private TimeSeriesArray() {}

    static boolean isIntegral(Object v) {
        return v instanceof long[] || v instanceof int[] || v instanceof short[] || v instanceof byte[];
    }

    static boolean isNumeric(Object v) {
        return isIntegral(v) || v instanceof double[] || v instanceof float[];
    }

    /** boolean[] or an integral array (whose values must still be checked with {@link #invalidMaskIndex}). */
    static boolean isMaskType(Object v) {
        return v instanceof boolean[] || isIntegral(v);
    }

    static int length(Object array) {
        return java.lang.reflect.Array.getLength(array);
    }

    static long integralAt(Object a, int i) {
        if (a instanceof long[] x) return x[i];
        if (a instanceof int[] x) return x[i];
        if (a instanceof short[] x) return x[i];
        if (a instanceof byte[] x) return x[i];
        throw new IllegalArgumentException("Not an integral array: " + typeName(a));
    }

    /** First index whose value is not 0/1, or -1 if the mask is valid. Requires {@link #isMaskType}. */
    static int invalidMaskIndex(Object mask) {
        if (mask instanceof boolean[]) return -1;
        for (int i = 0, n = length(mask); i < n; i++) {
            long v = integralAt(mask, i);
            if (v != 0 && v != 1) return i;
        }
        return -1;
    }

    /** One element, no allocation beyond the boxed result: Long for integral arrays, Double for floating. */
    static Number readNumeric(Object a, int i) {
        if (a instanceof double[] x) return x[i];
        if (a instanceof float[] x) return (double) x[i];
        return integralAt(a, i);
    }

    /** Any numeric element as double (float and integral values widened). */
    static double readDouble(Object a, int i) {
        if (a instanceof double[] x) return x[i];
        if (a instanceof float[] x) return x[i];
        return integralAt(a, i);
    }

    /** One mask element. Throws IllegalStateException for an integral value other than 0/1. */
    static boolean readMask(Object mask, int i) {
        if (mask instanceof boolean[] b) return b[i];
        long v = integralAt(mask, i);
        if (v == 0 || v == 1) return v == 1;
        throw new IllegalStateException("invalid value " + v + " at index " + i + "; expected 0 or 1");
    }

    /** Primitive copy of [start, end), same element type as the source. */
    static Object copyRange(Object a, int start, int end) {
        if (a instanceof long[] x) return Arrays.copyOfRange(x, start, end);
        if (a instanceof double[] x) return Arrays.copyOfRange(x, start, end);
        if (a instanceof int[] x) return Arrays.copyOfRange(x, start, end);
        if (a instanceof float[] x) return Arrays.copyOfRange(x, start, end);
        if (a instanceof short[] x) return Arrays.copyOfRange(x, start, end);
        if (a instanceof byte[] x) return Arrays.copyOfRange(x, start, end);
        throw new IllegalArgumentException("Not a numeric array: " + typeName(a));
    }

    /**
     * Copy of {@code a} with element {@code i} replaced; same primitive type, original untouched. Strict coercion:
     * integer arrays accept only integer input within the element type's range; floating arrays accept integer
     * input only if exactly representable, and finite floating input (rounded to nearest for float[]).
     * Throws IllegalArgumentException (message without the property name) if the value does not fit.
     */
    static Object copyAndSet(Object a, int i, Object value) {
        boolean floatingInput = value instanceof Double || value instanceof Float;
        if (!floatingInput && !(value instanceof Long || value instanceof Integer || value instanceof Short
                || value instanceof Byte)) {
            throw new IllegalArgumentException("expected an INTEGER or FLOAT but got " + typeName(value));
        }
        Number n = (Number) value;
        if (floatingInput && !Double.isFinite(n.doubleValue())) {
            throw new IllegalArgumentException("value " + value + " is not finite");
        }
        if (a instanceof double[] x) {
            double d = n.doubleValue();
            if (!floatingInput && !exact(d, n.longValue())) throw notExact(value, a);
            double[] c = x.clone();
            c[i] = d;
            return c;
        }
        if (a instanceof float[] x) {
            float f = n.floatValue();
            if (floatingInput && Float.isInfinite(f)) throw outOfRange(value, a);
            if (!floatingInput && !exact(f, n.longValue())) throw notExact(value, a);
            float[] c = x.clone();
            c[i] = f;
            return c;
        }
        if (floatingInput) {
            throw new IllegalArgumentException(
                    "FLOAT value " + value + " cannot be stored in integer array " + typeName(a));
        }
        long v = n.longValue();
        if (a instanceof long[] x) {
            long[] c = x.clone();
            c[i] = v;
            return c;
        }
        if (a instanceof int[] x) {
            if (v != (int) v) throw outOfRange(value, a);
            int[] c = x.clone();
            c[i] = (int) v;
            return c;
        }
        if (a instanceof short[] x) {
            if (v != (short) v) throw outOfRange(value, a);
            short[] c = x.clone();
            c[i] = (short) v;
            return c;
        }
        if (a instanceof byte[] x) {
            if (v != (byte) v) throw outOfRange(value, a);
            byte[] c = x.clone();
            c[i] = (byte) v;
            return c;
        }
        throw new IllegalArgumentException("Not a numeric array: " + typeName(a));
    }

    /** Copy of the mask with element {@code i} set; preserves boolean[] or the integral 0/1 representation. */
    static Object copyAndSetMask(Object mask, int i, boolean played) {
        int bit = played ? 1 : 0;
        if (mask instanceof boolean[] x) {
            boolean[] c = x.clone();
            c[i] = played;
            return c;
        }
        if (mask instanceof long[] x) {
            long[] c = x.clone();
            c[i] = bit;
            return c;
        }
        if (mask instanceof int[] x) {
            int[] c = x.clone();
            c[i] = bit;
            return c;
        }
        if (mask instanceof short[] x) {
            short[] c = x.clone();
            c[i] = (short) bit;
            return c;
        }
        if (mask instanceof byte[] x) {
            byte[] c = x.clone();
            c[i] = (byte) bit;
            return c;
        }
        throw new IllegalArgumentException("Not a mask array: " + typeName(mask));
    }

    /** Copy padded (or cut) to {@code n}; same primitive type, new positions are Java zero / false. */
    static Object copyOfLength(Object a, int n) {
        if (a instanceof long[] x) return Arrays.copyOf(x, n);
        if (a instanceof double[] x) return Arrays.copyOf(x, n);
        if (a instanceof boolean[] x) return Arrays.copyOf(x, n);
        if (a instanceof int[] x) return Arrays.copyOf(x, n);
        if (a instanceof float[] x) return Arrays.copyOf(x, n);
        if (a instanceof short[] x) return Arrays.copyOf(x, n);
        if (a instanceof byte[] x) return Arrays.copyOf(x, n);
        throw new IllegalArgumentException("Not a time-series array: " + typeName(a));
    }

    private static boolean exact(double d, long v) {
        return d >= -0x1p63 && d < 0x1p63 && (long) d == v;
    }

    private static IllegalArgumentException notExact(Object value, Object a) {
        return new IllegalArgumentException(
                "INTEGER value " + value + " cannot be represented exactly in " + typeName(a));
    }

    private static IllegalArgumentException outOfRange(Object value, Object a) {
        return new IllegalArgumentException("value " + value + " is outside the range of " + typeName(a));
    }

    /**
     * Value handed back to Cypher. Primitive arrays become Cypher lists as-is, except byte[], which Neo4j would
     * expose as BYTES rather than LIST&lt;INTEGER&gt;, so it is widened to long[].
     */
    static Object toCypherList(Object a) {
        if (a instanceof byte[] x) {
            long[] out = new long[x.length];
            for (int i = 0; i < x.length; i++) out[i] = x[i];
            return out;
        }
        return a;
    }

    static String typeName(Object v) {
        return v == null ? "null" : v.getClass().getSimpleName();
    }
}
