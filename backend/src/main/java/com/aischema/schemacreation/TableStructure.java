package com.aischema.schemacreation;

import com.fasterxml.jackson.annotation.JsonProperty;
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
public record TableStructure(
        @JsonProperty("tables") List<Table> tables) {

    /**
     * Allowed SQL column data types supported by the schema generator.
     */
    public enum ColumnType { INTEGER, BIGINT, VARCHAR, TEXT, NUMERIC, BOOLEAN, DATE, TIMESTAMP }

    /**
     * Represents a single database table and its ordered list of columns.
     */
    public record Table(
            @JsonProperty("name") String name,
            @JsonProperty("columns") List<Column> columns) {
        /** Returns this table's primary key column name, or null if none exists. */
        public String primaryKey() {
            return columns.stream().filter(c -> Boolean.TRUE.equals(c.primaryKey())).map(Column::name).findFirst().orElse(null);
        }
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
    public static TableStructure fromJson(String text) {
        return MAPPER.readValue(text, TableStructure.class);
    }

    /**
     * Converts a raw map (e.g. from /freeze-schema) into a TableStructure,
     * rejecting unknown fields.
     */
    public static TableStructure fromMap(Map<String, Object> data) {
        return MAPPER.convertValue(data, TableStructure.class);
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
    public TableStructure clearUnusedSizes() {
        var cleanedTables = tables.stream().map(t -> new Table(t.name(), t.columns().stream().map(c -> new Column(
                c.name(), c.type(),
                c.type() == ColumnType.VARCHAR ? c.length() : null,
                c.type() == ColumnType.NUMERIC ? c.precision() : null,
                c.type() == ColumnType.NUMERIC ? c.scale() : null,
                c.primaryKey(), c.nullable(), c.unique(), c.foreignKey(), c.allowedValues())).toList())).toList();
        return new TableStructure(cleanedTables);
    }
}
