package com.aischema.databasecreation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.ColumnType;
import com.aischema.schemacreation.TableStructure.Table;
import java.util.List;
import org.junit.jupiter.api.Test;

class SQLConverterTest {

    private static Column col(String name, ColumnType type, Integer len, Integer prec, Integer scale,
            boolean pk, boolean nullable, boolean unique, String fk, List<String> allowed) {
        return new Column(name, type, len, prec, scale, pk, nullable, unique, fk, allowed);
    }

    @Test
    void createTableAndConstraintsMatchRules() {
        Table books = new Table("books", List.of(
                col("book_id", ColumnType.INTEGER, null, null, null, true, false, true, null, null),
                col("isbn", ColumnType.VARCHAR, 255, null, null, false, false, true, null, null),
                col("price", ColumnType.NUMERIC, null, 10, 2, false, false, false, null, null),
                col("status", ColumnType.VARCHAR, 20, null, null, false, false, false, null,
                        List.of("pending", "shipped", "O'Brien"))));

        Table loans = new Table("loans", List.of(
                col("loan_id", ColumnType.INTEGER, null, null, null, true, false, false, null, null),
                col("book_id", ColumnType.INTEGER, null, null, null, false, false, false, "books.book_id", null)));

        TableStructure schema = new TableStructure(List.of(books, loans));
        List<String> creates = SQLConverter.createTableStatements(schema);
        String booksSql = creates.get(0);

        assertTrue(booksSql.contains("\"app_data\".\"books\""));
        assertTrue(booksSql.contains("\"book_id\" INTEGER PRIMARY KEY"));
        assertFalse(booksSql.contains("\"book_id\" INTEGER PRIMARY KEY NOT NULL"));
        assertFalse(booksSql.contains("\"book_id\" INTEGER PRIMARY KEY UNIQUE"));
        assertTrue(booksSql.contains("\"isbn\" VARCHAR(255) NOT NULL UNIQUE"));
        assertTrue(booksSql.contains("\"price\" NUMERIC(10, 2) NOT NULL"));
        assertTrue(booksSql.contains("CHECK (\"status\" IN ('pending', 'shipped', 'O''Brien'))"));

        List<String> fks = SQLConverter.foreignKeyStatements(schema);
        assertEquals(1, fks.size());
        assertEquals("ALTER TABLE \"app_data\".\"loans\" ADD FOREIGN KEY (\"book_id\") REFERENCES \"app_data\".\"books\" (\"book_id\")",
                fks.get(0));
    }

    @Test
    void quoteAndLiteralEscapeEmbeddedQuotes() {
        assertEquals("\"my\"\"col\"", SQLConverter.quote("my\"col"));
        assertEquals("'O''Brien'", SQLConverter.literal("O'Brien"));
    }
}
