package io.github.timeseries.neo4j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import org.neo4j.graphdb.Entity;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Relationship;
import org.neo4j.graphdb.Transaction;

/** Sole owner of the {@code (:_TimeSeriesSchema)} metadata nodes. */
public final class TimeSeriesSchemaRegistry {

    static final Label SCHEMA_LABEL = Label.label("_TimeSeriesSchema");
    static final String CONSTRAINT_NAME = "timeseries_schema_label";

    private TimeSeriesSchemaRegistry() {}

    public static Optional<TimeSeriesSchema> get(Transaction tx, String label) {
        return Optional.ofNullable(tx.findNode(SCHEMA_LABEL, "label", label)).map(TimeSeriesSchemaRegistry::read);
    }

    public static Stream<TimeSeriesSchema> all(Transaction tx) {
        return tx.findNodes(SCHEMA_LABEL).stream().map(TimeSeriesSchemaRegistry::read);
    }

    /** The single schema governing the entity; throws if there is none or more than one. */
    public static TimeSeriesSchema resolve(Transaction tx, Entity entity) {
        var matching = matching(entity, label -> get(tx, label));
        String error = resolutionError(entity, matching);
        if (error != null) throw new IllegalArgumentException(error);
        return matching.get(0);
    }

    /** Registered schemas for the entity's labels, sorted by label. One index seek per label. */
    static List<TimeSeriesSchema> matching(Entity entity, Function<String, Optional<TimeSeriesSchema>> lookup) {
        var result = new ArrayList<TimeSeriesSchema>();
        // ponytail: relationships match nothing until relationship-type schemas exist.
        if (entity instanceof Node n) {
            for (Label l : n.getLabels()) lookup.apply(l.name()).ifPresent(result::add);
        }
        result.sort(Comparator.comparing(TimeSeriesSchema::label));
        return result;
    }

    /** Why {@code matching} does not identify exactly one schema, or null if it does. */
    static String resolutionError(Entity entity, List<TimeSeriesSchema> matching) {
        if (matching.size() == 1) return null;
        if (matching.isEmpty()) return "No time-series schema registered for " + describe(entity);
        return "Entity matches multiple time-series schemas: "
                + String.join(", ", matching.stream().map(TimeSeriesSchema::label).toList());
    }

    private static String describe(Entity e) {
        if (e instanceof Node n) {
            var labels = new ArrayList<String>();
            n.getLabels().forEach(l -> labels.add(l.name()));
            labels.sort(null);
            return "entity with labels " + labels;
        }
        if (e instanceof Relationship r) return "relationship of type " + r.getType().name();
        return "entity " + e.getElementId();
    }

    /** Idempotent for an identical definition; refuses to overwrite a different one. */
    public static TimeSeriesSchema create(Transaction tx, String label, String maskProperty, List<String> statistics) {
        var schema = new TimeSeriesSchema(label, maskProperty, statistics);
        var existing = get(tx, label);
        if (existing.isPresent()) {
            if (existing.get().equals(schema)) return schema;
            throw new IllegalArgumentException("A different time-series schema already exists for label '" + label
                    + "': " + existing.get() + ". Drop it first with timeseries.schema.drop.");
        }
        Node n = tx.createNode(SCHEMA_LABEL);
        n.setProperty("label", schema.label());
        n.setProperty("maskProperty", schema.maskProperty());
        n.setProperty("statistics", schema.statistics().toArray(String[]::new));
        return schema;
    }

    /** Deletes only the metadata node. Returns false if there was none. */
    public static boolean drop(Transaction tx, String label) {
        Node n = tx.findNode(SCHEMA_LABEL, "label", label);
        if (n == null) return false;
        n.delete();
        return true;
    }

    /**
     * Creates the uniqueness constraint in its own transaction (schema and data writes cannot share one).
     * The calling procedure must run in {@code Mode.SCHEMA}.
     */
    static void ensureConstraint(GraphDatabaseService db) {
        try (Transaction tx = db.beginTx()) {
            tx.execute("CREATE CONSTRAINT " + CONSTRAINT_NAME + " IF NOT EXISTS FOR (s:_TimeSeriesSchema) "
                    + "REQUIRE s.label IS UNIQUE");
            tx.commit();
        }
    }

    private static TimeSeriesSchema read(Node n) {
        try {
            return new TimeSeriesSchema((String) n.getProperty("label", null),
                    (String) n.getProperty("maskProperty", null),
                    Arrays.asList((String[]) n.getProperty("statistics", null)));
        } catch (RuntimeException e) { // ClassCast, NPE, IllegalArgument
            // no cause chaining: Neo4j reports only the root cause to the client
            throw new IllegalStateException("Corrupted time-series schema metadata node " + n.getElementId()
                    + ": " + e);
        }
    }
}
