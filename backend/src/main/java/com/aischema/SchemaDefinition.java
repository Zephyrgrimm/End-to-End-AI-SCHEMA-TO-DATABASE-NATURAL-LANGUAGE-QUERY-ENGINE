package com.aischema;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * JSON structure for a database schema, represented as Java records.
 * Reused by later phases when loading frozen_schema.json.
 */
public record SchemaDefinition(
        @JsonProperty("tables") List<Table> tables) {

    /**
     * Allowed SQL column data types supported by the schema generator.
     */
    public enum ColumnType {
        INTEGER,
        BIGINT,
        VARCHAR,
        TEXT,
        NUMERIC,
        BOOLEAN,
        DATE,
        TIMESTAMP
    }

    /**
     * Represents a single database table and its ordered list of columns.
     */
    public record Table(
            @JsonProperty("name") String name,
            @JsonProperty("columns") List<Column> columns) {
    }

    /**
     * Represents a single column definition with all 10 schema fields.
     */
    public record Column(
            @JsonProperty("name") String name,
            @JsonProperty("type") ColumnType type,
            @JsonProperty("length") Integer length,
            @JsonProperty("precision") Integer precision,
            @JsonProperty("scale") Integer scale,
            @JsonProperty("primary_key") Boolean primaryKey,
            @JsonProperty("nullable") Boolean nullable,
            @JsonProperty("unique") Boolean unique,
            @JsonProperty("foreign_key") String foreignKey,
            @JsonProperty("allowed_values") List<String> allowedValues) {
    }

    // Shared immutable Jackson 3 mapper: rejects unknown fields and preserves
    // record field order.
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .build();

    // 2-space pretty printer for readable schema output and frozen_schema.json.
    private static final DefaultPrettyPrinter PRETTY_PRINTER = new DefaultPrettyPrinter()
            .withObjectIndenter(new DefaultIndenter("  ", "\n"))
            .withArrayIndenter(new DefaultIndenter("  ", "\n"));

    /**
     * Parses a JSON string into a SchemaDefinition, rejecting unknown fields.
     */
    public static SchemaDefinition fromJson(String text) {
        return MAPPER.readValue(text, SchemaDefinition.class);
    }

    /**
     * Converts a raw map (e.g. from /freeze-schema) into a SchemaDefinition,
     * rejecting unknown fields.
     */
    public static SchemaDefinition fromMap(Map<String, Object> data) {
        return MAPPER.convertValue(data, SchemaDefinition.class);
    }

    /**
     * Serializes this schema to pretty-printed JSON with 2-space indentation and
     * nulls included.
     */
    public String toPrettyJson() {
        return MAPPER.writer().with(PRETTY_PRINTER).writeValueAsString(this);
    }

    /**
     * Returns a copy of this schema with unused size fields (length, precision,
     * scale) set to null.
     */
    public SchemaDefinition clearUnusedSizes() {
        List<Table> cleanedTables = new ArrayList<>();
        for (Table table : tables) {
            List<Column> cleanedColumns = new ArrayList<>();
            for (Column col : table.columns()) {
                Integer length = col.type() == ColumnType.VARCHAR ? col.length() : null;
                Integer precision = col.type() == ColumnType.NUMERIC ? col.precision() : null;
                Integer scale = col.type() == ColumnType.NUMERIC ? col.scale() : null;
                cleanedColumns.add(new Column(col.name(), col.type(), length, precision, scale,
                        col.primaryKey(), col.nullable(), col.unique(), col.foreignKey(), col.allowedValues()));
            }
            cleanedTables.add(new Table(table.name(), cleanedColumns));
        }
        return new SchemaDefinition(cleanedTables);
    }
}
