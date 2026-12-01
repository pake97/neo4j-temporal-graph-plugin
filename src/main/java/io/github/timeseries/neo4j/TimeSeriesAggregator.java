package io.github.timeseries.neo4j;

import io.github.timeseries.neo4j.TimeSeriesStore.Series;

/**
 * Mask-aware aggregations over primitive arrays. Only indices whose mask is true/1 are observations; zero is an
 * ordinary value. Ranges are half-open [start, end) and must already be checked. Integral arrays aggregate in
 * long (sum/min/max) and floating arrays in double (float widened); avg/stddev are always double.
 */
public final class TimeSeriesAggregator {

    private TimeSeriesAggregator() {}

    public static long count(Series s, int start, int end) {
        long n = 0;
        for (int i = start; i < end; i++) if (s.played(i)) n++;
        return n;
    }

    /** Long for integral arrays (throws on overflow), Double for floating. Typed zero when nothing observed. */
    public static Number sum(Series s, int start, int end) {
        Object v = s.values();
        if (TimeSeriesArray.isIntegral(v)) {
            long acc = 0;
            try {
                for (int i = start; i < end; i++) if (s.played(i)) acc = Math.addExact(acc, TimeSeriesArray.integralAt(v, i));
            } catch (ArithmeticException e) {
                throw new ArithmeticException("Integer overflow summing '" + s.statistic() + "' (entity "
                        + s.elementId() + "); the result exceeds the 64-bit integer range");
            }
            return acc;
        }
        double acc = 0;
        for (int i = start; i < end; i++) if (s.played(i)) acc += TimeSeriesArray.readDouble(v, i);
        return acc;
    }

    /** Null when nothing observed. */
    public static Double avg(Series s, int start, int end) {
        double[] w = welford(s, start, end);
        return w[0] == 0 ? null : w[1];
    }

    /** Population standard deviation sqrt(sum((x - mean)^2) / n). Null when n = 0, 0.0 when n = 1. */
    public static Double stddev(Series s, int start, int end) {
        double[] w = welford(s, start, end);
        return w[0] == 0 ? null : Math.sqrt(w[2] / w[0]);
    }

    public static Number min(Series s, int start, int end) {
        return extreme(s, start, end, -1);
    }

    public static Number max(Series s, int start, int end) {
        return extreme(s, start, end, 1);
    }

    /** Last n observed values, chronological. long[] for integral arrays, double[] for floating. */
    public static Object lastN(Series s, long n) {
        int start = lastNStart(s, n), end = s.length();
        Object v = s.values();
        boolean integral = TimeSeriesArray.isIntegral(v);
        int k = (int) count(s, start, end);
        long[] longs = integral ? new long[k] : null;
        double[] doubles = integral ? null : new double[k];
        int j = 0;
        for (int i = start; i < end; i++) {
            if (!s.played(i)) continue;
            if (integral) longs[j++] = TimeSeriesArray.integralAt(v, i);
            else doubles[j++] = TimeSeriesArray.readDouble(v, i);
        }
        return integral ? longs : doubles;
    }

    public static Double avgLastN(Series s, long n) {
        return avg(s, lastNStart(s, n), s.length());
    }

    public static Number sumLastN(Series s, long n) {
        return sum(s, lastNStart(s, n), s.length());
    }

    /**
     * Smallest index such that [index, length) holds the last min(n, observed) observations. Scans backward and
     * stops after n observations, so the cost is proportional to the tail, not the series.
     */
    static int lastNStart(Series s, long n) {
        if (n < 0) throw new IllegalArgumentException("n must be non-negative, got " + n);
        int i = s.length();
        for (long seen = 0; seen < n && i > 0; ) {
            if (s.played(--i)) seen++;
        }
        return i;
    }

    /** {n, mean, M2} by Welford's online algorithm. */
    private static double[] welford(Series s, int start, int end) {
        Object v = s.values();
        double n = 0, mean = 0, m2 = 0;
        for (int i = start; i < end; i++) {
            if (!s.played(i)) continue;
            double x = TimeSeriesArray.readDouble(v, i);
            n++;
            double delta = x - mean;
            mean += delta / n;
            m2 += delta * (x - mean);
        }
        return new double[] {n, mean, m2};
    }

    /** sign 1 = max, -1 = min. Null when nothing observed. */
    private static Number extreme(Series s, int start, int end, int sign) {
        Object v = s.values();
        boolean integral = TimeSeriesArray.isIntegral(v);
        Number best = null;
        long bestLong = 0;
        double bestDouble = 0;
        for (int i = start; i < end; i++) {
            if (!s.played(i)) continue;
            if (integral) {
                long x = TimeSeriesArray.integralAt(v, i);
                if (best == null || Long.compare(x, bestLong) * sign > 0) best = bestLong = x;
            } else {
                double x = TimeSeriesArray.readDouble(v, i);
                if (best == null || Double.compare(x, bestDouble) * sign > 0) best = bestDouble = x;
            }
        }
        return best;
    }
}
