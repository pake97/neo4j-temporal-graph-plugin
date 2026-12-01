package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TimeSeriesValidatorTest {

    static final TimeSeriesSchema SCHEMA = new TimeSeriesSchema("Player", "playedMask", List.of("points", "assists"));

    static List<String> errors(Map<String, Object> props) {
        var r = TimeSeriesValidator.validate(SCHEMA, props::get);
        assertEquals(r.errors().isEmpty(), r.valid());
        return r.errors();
    }

    static Map<String, Object> valid() {
        var m = new HashMap<String, Object>();
        m.put("points", new long[] {10, 20});
        m.put("assists", new long[] {1, 2});
        m.put("playedMask", new boolean[] {true, true});
        return m;
    }

    @Test
    void validBooleanMask() {
        assertEquals(List.of(), errors(valid()));
    }

    @Test
    void zeroIsAValidObservation() {
        var m = new HashMap<String, Object>(Map.of("points", new long[] {0}, "assists", new long[] {0},
                "playedMask", new boolean[] {true}));
        assertEquals(List.of(), errors(m));
    }

    @Test
    void mixedNumericTypesAndEveryPrimitiveNumericArray() {
        for (Object arr : new Object[] {new long[2], new int[2], new short[2], new byte[2], new double[2],
                new float[2]}) {
            var m = valid();
            m.put("assists", arr);
            assertEquals(List.of(), errors(m), arr.getClass().getSimpleName());
        }
    }

    @Test
    void integerMasks() {
        var m = new HashMap<String, Object>(Map.of("points", new long[3], "assists", new double[3]));
        m.put("playedMask", new long[] {1, 0, 1});
        assertEquals(List.of(), errors(m));
        m.put("playedMask", new int[] {1, 0, 1});
        assertEquals(List.of(), errors(m));
        m.put("playedMask", new long[] {1, 2, 0});
        assertEquals(List.of("Mask 'playedMask' has invalid value 2 at index 1; expected 0 or 1"), errors(m));
        m.put("playedMask", new long[] {-1, 0, 1});
        assertEquals(List.of("Mask 'playedMask' has invalid value -1 at index 0; expected 0 or 1"), errors(m));
    }

    @Test
    void floatAndScalarMasksRejected() {
        var m = valid();
        m.put("playedMask", new double[] {1, 1});
        assertEquals(List.of("Mask 'playedMask' has unsupported type double[]; expected boolean[] or an integer "
                + "array of 0/1"), errors(m));
        m.put("playedMask", true);
        assertTrue(errors(m).get(0).contains("unsupported type Boolean"));
    }

    @Test
    void missingMask() {
        var m = valid();
        m.remove("playedMask");
        assertEquals(List.of("Missing mask property 'playedMask'"), errors(m));
    }

    @Test
    void scalarAndNonNumericStatistics() {
        var m = valid();
        m.put("points", 10L);
        m.put("assists", new String[] {"a", "b"});
        assertEquals(List.of("Property 'points' has unsupported type Long; expected a numeric array",
                "Property 'assists' has unsupported type String[]; expected a numeric array"), errors(m));
    }

    @Test
    void accumulatesAllErrors() {
        var m = valid();
        m.put("playedMask", new boolean[82]);
        m.put("points", new long[81]);
        m.remove("assists");
        assertEquals(List.of("Property 'points' has length 81 but mask 'playedMask' has length 82",
                "Missing time-series property 'assists'"), errors(m));
    }
}
