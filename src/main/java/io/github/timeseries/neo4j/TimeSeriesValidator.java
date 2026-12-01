package io.github.timeseries.neo4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.neo4j.graphdb.Entity;

/** All data-validity rules. Reports every problem found; never throws for invalid data. */
public final class TimeSeriesValidator {

    public record ValidationResult(boolean valid, List<String> errors) {
        static ValidationResult of(List<String> errors) {
            return new ValidationResult(errors.isEmpty(), List.copyOf(errors));
        }
    }

    private TimeSeriesValidator() {}

    public static ValidationResult validate(Entity entity, TimeSeriesSchema schema) {
        return validate(schema, key -> entity.getProperty(key, null));
    }

    /** Pure core: {@code property} returns the stored value or null when absent. */
    static ValidationResult validate(TimeSeriesSchema schema, Function<String, Object> property) {
        var errors = new ArrayList<String>();
        String maskName = schema.maskProperty();
        Object mask = property.apply(maskName);
        Integer maskLength = null;

        String maskError = maskError(maskName, mask);
        if (maskError != null) {
            errors.add(maskError);
        } else {
            int bad = TimeSeriesArray.invalidMaskIndex(mask);
            if (bad >= 0) errors.add(invalidMaskValue(maskName, TimeSeriesArray.integralAt(mask, bad), bad));
            maskLength = TimeSeriesArray.length(mask);
        }
        for (String stat : schema.statistics()) {
            String e = statisticError(stat, property.apply(stat), maskName, maskLength);
            if (e != null) errors.add(e);
        }
        return ValidationResult.of(errors);
    }

    /** Presence and type of the mask (values are not scanned). Null if fine. */
    static String maskError(String maskName, Object mask) {
        if (mask == null) return "Missing mask property '" + maskName + "'";
        if (!TimeSeriesArray.isMaskType(mask)) {
            return "Mask '" + maskName + "' has unsupported type " + TimeSeriesArray.typeName(mask)
                    + "; expected boolean[] or an integer array of 0/1";
        }
        return null;
    }

    static String invalidMaskValue(String maskName, long value, int index) {
        return "Mask '" + maskName + "' has invalid value " + value + " at index " + index + "; expected 0 or 1";
    }

    /** Presence, type and length of one statistic. {@code maskLength} null skips the length check. Null if fine. */
    static String statisticError(String stat, Object value, String maskName, Integer maskLength) {
        if (value == null) return "Missing time-series property '" + stat + "'";
        if (!TimeSeriesArray.isNumeric(value)) {
            return "Property '" + stat + "' has unsupported type " + TimeSeriesArray.typeName(value)
                    + "; expected a numeric array";
        }
        if (maskLength != null && TimeSeriesArray.length(value) != maskLength) {
            return "Property '" + stat + "' has length " + TimeSeriesArray.length(value) + " but mask '" + maskName
                    + "' has length " + maskLength;
        }
        return null;
    }

    /** Resolves the entity's schema via {@code lookup} (label -> schema) and validates against it. */
    public static ValidationResult validate(Entity entity, Function<String, Optional<TimeSeriesSchema>> lookup) {
        var matching = TimeSeriesSchemaRegistry.matching(entity, lookup);
        String error = TimeSeriesSchemaRegistry.resolutionError(entity, matching);
        return error != null ? ValidationResult.of(List.of(error)) : validate(entity, matching.get(0));
    }
}
