package com.aischema.schemacreation;

import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.ColumnType;
import com.aischema.schemacreation.TableStructure.Table;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

/** Cleans user prompts and validates generated or edited database schemas. */
public class Validator {

    private static final int MIN_INPUT_CHARS = 10;
    private static final int MAX_INPUT_CHARS = 2000;
    private static final int MAX_IDENTIFIER_LENGTH = 63;
    private static final int MIN_UNIQUE_RECORDS = 50; // Phase 2 seeds 50-100 rows per table
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final Pattern CONTROL_CHARS_PATTERN = Pattern.compile("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]");
    private static final Set<String> RESERVED_WORDS = Set.of(
            "all", "analyse", "analyze", "and", "any", "array", "as", "asc", "both", "case", "cast", "check",
            "collate", "column", "constraint", "create", "current_date", "current_time", "current_timestamp",
            "current_user", "default", "desc", "distinct", "do", "else", "end", "except", "false", "fetch",
            "for", "foreign", "from", "grant", "group", "having", "in", "index", "initially", "intersect",
            "into", "key", "leading", "limit", "localtime", "localtimestamp", "not", "null", "offset", "on",
            "only", "or", "order", "placing", "primary", "references", "returning", "select", "session_user",
            "some", "symmetric", "table", "then", "to", "trailing", "true", "union", "unique", "user",
            "using", "variadic", "when", "where", "window", "with");

    /**
     * Cleans the user's raw prompt, checks its length, and wraps it in data tags.
     */
    public static String cleanInput(String rawText) {
        String text = CONTROL_CHARS_PATTERN.matcher(rawText == null ? "" : rawText).replaceAll("")
                .replace("\r\n", "\n").replace("\r", "\n")
                .replaceAll("[ \\t]+", " ").replaceAll("\\n[ \\t]*\\n+", "\n").trim();
        if (text.length() < MIN_INPUT_CHARS) {
            throw new AppException(HttpStatus.BAD_REQUEST,
                    "Please describe your app in a bit more detail, for example: 'An order management system with customers and orders'.");
        }
        if (text.length() > MAX_INPUT_CHARS) {
            throw new AppException(HttpStatus.BAD_REQUEST,
                    "Your description is too long. Please keep it under " + MAX_INPUT_CHARS + " characters.");
        }
        return "<user_description>" + text + "</user_description>";
    }

    /**
     * Converts a JSON parsing exception into a short, friendly list of error
     * messages.
     */
    public static List<String> describeParseError(Exception e) {
        if (e instanceof UnrecognizedPropertyException upe) {
            return List.of("Unknown field '" + upe.getPropertyName() + "'. Please remove or fix this field name.");
        }
        if (e instanceof InvalidFormatException ife && ife.getTargetType() == ColumnType.class) {
            String allowed = Arrays.stream(ColumnType.values()).map(Enum::name).collect(Collectors.joining(", "));
            return List.of("Invalid column type '" + ife.getValue() + "'. Allowed types are: " + allowed + ".");
        }
        return List.of("The schema could not be read. Please check the JSON format and field names.");
    }

    /**
     * Validates a TableStructure against required fields and all relational
     * rules.
     */
    public static List<String> validateSchema(TableStructure schema) {
        List<String> requiredErrors = checkRequiredFields(schema);
        if (!requiredErrors.isEmpty())
            return requiredErrors;

        List<String> errors = new ArrayList<>();
        List<Table> tables = schema.tables();
        if (tables.size() < 2)
            errors.add("Schema must contain at least 2 tables (found " + tables.size() + ").");

        Map<String, Table> tableMap = new HashMap<>();
        for (Table table : tables) {
            if (tableMap.putIfAbsent(table.name(), table) != null) {
                errors.add("Duplicate table name '" + table.name() + "'. Every table must have a unique name.");
            }
        }
        Set<String> connected = new HashSet<>();
        for (Table table : tables)
            validateTable(table, tableMap, connected, errors);
        for (Table table : tables) {
            if (!connected.contains(table.name())) {
                errors.add("Table '" + table.name()
                        + "' is disconnected. Every table must be linked to at least one other table via a foreign key.");
            }
        }
        return errors;
    }

    /**
     * Check 0: ensures all mandatory fields are present before deeper checks run.
     */
    private static List<String> checkRequiredFields(TableStructure schema) {
        List<String> errors = new ArrayList<>();
        if (schema == null || schema.tables() == null) {
            errors.add("Schema is missing the required field 'tables'.");
            return errors;
        }
        for (int i = 0; i < schema.tables().size(); i++) {
            Table t = schema.tables().get(i);
            if (t == null) {
                errors.add("Table #" + (i + 1) + " must not be null.");
                continue;
            }
            String tLabel = (t.name() == null || t.name().isBlank()) ? "table #" + (i + 1) : t.name();
            requireField(t.name(), "Table #" + (i + 1), "name", errors);
            requireField(t.columns(), "Table '" + tLabel + "'", "columns", errors);
            if (t.columns() == null)
                continue;
            for (int j = 0; j < t.columns().size(); j++) {
                Column c = t.columns().get(j);
                if (c == null) {
                    errors.add("Column #" + (j + 1) + " in table '" + tLabel + "' must not be null.");
                    continue;
                }
                String cLabel = (c.name() == null || c.name().isBlank()) ? tLabel + ".column #" + (j + 1)
                        : tLabel + "." + c.name();
                requireField(c.name(), "Column #" + (j + 1) + " in table '" + tLabel + "'", "name", errors);
                requireField(c.type(), "Column '" + cLabel + "'", "type", errors);
                requireField(c.primaryKey(), "Column '" + cLabel + "'", "primary_key", errors);
                requireField(c.nullable(), "Column '" + cLabel + "'", "nullable", errors);
                requireField(c.unique(), "Column '" + cLabel + "'", "unique", errors);
            }
        }
        return errors;
    }

    /**
     * Adds a missing-field error when a required value is null or a blank string.
     */
    private static void requireField(Object value, String where, String fieldName, List<String> errors) {
        if (value == null || (value instanceof String s && s.isBlank())) {
            errors.add(where + " is missing the required field '" + fieldName + "'.");
        }
    }

    /**
     * Validates one table's name, columns, primary key, types, foreign keys, and
     * allowed values.
     */
    private static void validateTable(Table table, Map<String, Table> tableMap, Set<String> connected,
            List<String> errors) {
        String tableName = table.name();
        validateIdentifier("Table", tableName, errors);
        if (table.columns().isEmpty()) {
            errors.add("Table '" + tableName + "' must have at least one column.");
            return;
        }

        Set<String> seenColumns = new HashSet<>();
        int pkCount = 0;
        for (Column col : table.columns()) {
            String colPath = tableName + "." + col.name();
            if (!seenColumns.add(col.name()))
                errors.add("Table '" + tableName + "' has a duplicate column name '" + col.name() + "'.");
            validateIdentifier("Column '" + colPath + "'", col.name(), errors);
            if (Boolean.TRUE.equals(col.primaryKey())) {
                pkCount++;
                if (col.type() != ColumnType.INTEGER)
                    errors.add("Primary key '" + colPath + "' must have type INTEGER (found " + col.type() + ").");
                if (Boolean.TRUE.equals(col.nullable()))
                    errors.add("Primary key '" + colPath + "' must have nullable set to false.");
                if (col.foreignKey() != null)
                    errors.add("Primary key '" + colPath + "' must not also be a foreign key.");
            }
            validateTypeConstraints(colPath, col, errors);
            validateForeignKey(tableName, colPath, col, tableMap, connected, errors);
            validateAllowedValues(colPath, col, errors);
            if (Boolean.TRUE.equals(col.unique()) && !Boolean.TRUE.equals(col.primaryKey())) {
                if (col.type() == ColumnType.BOOLEAN) {
                    errors.add("Column '" + colPath
                            + "' is a unique BOOLEAN, which can hold only 2 distinct values; each table gets at least "
                            + MIN_UNIQUE_RECORDS + " records.");
                }
                if (col.allowedValues() != null && col.allowedValues().size() < MIN_UNIQUE_RECORDS) {
                    errors.add("Column '" + colPath + "' is unique but has only " + col.allowedValues().size()
                            + " allowed_values; a unique column needs at least " + MIN_UNIQUE_RECORDS
                            + " distinct values because each table gets 50 to 100 records.");
                }
            }
        }
        if (pkCount != 1)
            errors.add("Table '" + tableName + "' must have exactly 1 primary key column (found " + pkCount + ").");
    }

    /**
     * Checks identifier length (<= 63), snake_case format, and PostgreSQL reserved
     * words.
     */
    private static void validateIdentifier(String label, String name, List<String> errors) {
        if (name.length() > MAX_IDENTIFIER_LENGTH)
            errors.add(label + " name '" + name + "' exceeds the maximum length of " + MAX_IDENTIFIER_LENGTH
                    + " characters.");
        if (!IDENTIFIER_PATTERN.matcher(name).matches())
            errors.add(label + " name '" + name
                    + "' must be snake_case (lowercase letters, digits, underscores, starting with a letter).");
        if (RESERVED_WORDS.contains(name.toLowerCase()))
            errors.add(label + " name '" + name + "' is a PostgreSQL reserved word. Use a different name.");
    }

    /** Checks positive size requirements for VARCHAR and NUMERIC. */
    private static void validateTypeConstraints(String colPath, Column col, List<String> errors) {
        if (col.type() == ColumnType.VARCHAR && (col.length() == null || col.length() <= 0)) {
            errors.add("Column '" + colPath + "' has type VARCHAR and must specify a positive 'length'.");
        } else if (col.type() == ColumnType.NUMERIC) {
            if (col.precision() == null || col.precision() <= 0)
                errors.add("Column '" + colPath + "' has type NUMERIC and must specify a positive 'precision'.");
            if (col.scale() == null || col.scale() < 0)
                errors.add("Column '" + colPath + "' has type NUMERIC and must specify a non-negative 'scale'.");
            else if (col.precision() != null && col.scale() > col.precision())
                errors.add("Column '" + colPath + "' has 'scale' (" + col.scale() + ") greater than 'precision' ("
                        + col.precision() + ").");
        }
    }

    /**
     * Validates foreign_key format, target table/column existence, PK target, and
     * type match.
     */
    private static void validateForeignKey(String tableName, String colPath, Column col,
            Map<String, Table> tableMap, Set<String> connected, List<String> errors) {
        if (col.foreignKey() == null)
            return;
        String[] parts = col.foreignKey().split("\\.", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            errors.add("Column '" + colPath + "' has invalid foreign_key '" + col.foreignKey()
                    + "'. Expected 'table.column' format.");
            return;
        }
        Table targetTable = tableMap.get(parts[0]);
        if (targetTable == null) {
            errors.add("Column '" + colPath + "' references unknown table '" + parts[0] + "' in foreign_key '"
                    + col.foreignKey() + "'.");
            return;
        }
        if (!parts[0].equals(tableName)) {
            connected.add(tableName);
            connected.add(parts[0]);
        }
        Column targetCol = null;
        for (Column c : targetTable.columns()) {
            if (c.name().equals(parts[1])) {
                targetCol = c;
                break;
            }
        }
        if (targetCol == null) {
            errors.add("Column '" + colPath + "' references unknown column '" + parts[1] + "' in table '" + parts[0]
                    + "'.");
            return;
        }
        if (!Boolean.TRUE.equals(targetCol.primaryKey()))
            errors.add("Column '" + colPath + "' foreign_key '" + col.foreignKey()
                    + "' must reference the primary key of table '" + parts[0] + "'.");
        if (col.type() != targetCol.type())
            errors.add("Column '" + colPath + "' has type " + col.type() + " which does not match referenced column '"
                    + col.foreignKey() + "' (" + targetCol.type() + ").");
    }

    /**
     * Validates allowed_values when present (VARCHAR/TEXT only, non-empty, unique,
     * fits length).
     */
    private static void validateAllowedValues(String colPath, Column col, List<String> errors) {
        List<String> values = col.allowedValues();
        if (values == null)
            return;
        if (col.type() != ColumnType.VARCHAR && col.type() != ColumnType.TEXT)
            errors.add(
                    "Column '" + colPath + "' has 'allowed_values', which is only allowed on VARCHAR or TEXT columns.");
        if (values.isEmpty()) {
            errors.add("Column '" + colPath + "' has an empty 'allowed_values' list. Use null if not applicable.");
            return;
        }
        Set<String> seen = new HashSet<>();
        for (String val : values) {
            if (val == null || val.isBlank())
                errors.add("Column '" + colPath + "' contains an empty value in 'allowed_values'.");
            else if (!seen.add(val))
                errors.add("Column '" + colPath + "' contains duplicate value '" + val + "' in 'allowed_values'.");
            else if (col.type() == ColumnType.VARCHAR && col.length() != null && col.length() > 0
                    && val.length() > col.length()) {
                errors.add("Column '" + colPath + "' has allowed_values entry '" + val + "' exceeding VARCHAR length "
                        + col.length() + ".");
            }
        }
    }
}
