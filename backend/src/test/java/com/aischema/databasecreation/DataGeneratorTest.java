package com.aischema.databasecreation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aischema.databasecreation.DataGenerator.GeneratedData;
import com.aischema.databasecreation.DataGenerator.TableRows;
import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.ColumnType;
import com.aischema.schemacreation.TableStructure.Table;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DataGeneratorTest {

    private static Column col(String name, ColumnType type, Integer len, boolean pk, boolean nullable,
            boolean unique, String fk, List<String> allowed) {
        return new Column(name, type, len, null, null, pk, nullable, unique, fk, allowed);
    }

    private static TableStructure sampleSchema() {
        Table members = new Table("members", List.of(
                col("member_id", ColumnType.INTEGER, null, true, false, false, null, null),
                col("email", ColumnType.VARCHAR, 120, false, false, true, null, null),
                col("mentor_id", ColumnType.INTEGER, null, false, true, false, "members.member_id", null)));

        Table cards = new Table("cards", List.of(
                col("card_id", ColumnType.INTEGER, null, true, false, false, null, null),
                col("member_id", ColumnType.INTEGER, null, false, false, true, "members.member_id", null),
                col("status", ColumnType.VARCHAR, 20, false, false, false, null, List.of("active", "blocked"))));

        Table books = new Table("books", List.of(
                col("book_id", ColumnType.INTEGER, null, true, false, false, null, null),
                col("title", ColumnType.VARCHAR, 120, false, false, false, null, null)));

        Table loans = new Table("loans", List.of(
                col("loan_id", ColumnType.INTEGER, null, true, false, false, null, null),
                col("member_id", ColumnType.INTEGER, null, false, false, false, "members.member_id", null),
                col("book_id", ColumnType.INTEGER, null, false, false, false, "books.book_id", null)));

        return new TableStructure(List.of(members, cards, books, loans));
    }

    @Test
    void generatesValidReproducibleData() {
        TableStructure schema = sampleSchema();
        DataGenerator gen = new DataGenerator(42L);
        GeneratedData first = gen.generate(schema);
        GeneratedData second = gen.generate(schema);

        assertTrue(gen.validate(schema, first).isEmpty());

        for (Table table : schema.tables()) {
            TableRows rows = first.tables().get(table.name());
            int n = rows.rows().size();
            assertTrue(n >= 50 && n <= 100);
            for (int i = 0; i < n; i++) {
                assertEquals(i + 1, rows.rows().get(i)[0]);
            }
        }

        // One-to-one unique FK: cards cannot exceed members
        int memberCount = first.tables().get("members").rows().size();
        int cardCount = first.tables().get("cards").rows().size();
        assertTrue(cardCount <= memberCount);

        // Unique email column has no duplicates
        Set<Object> emails = new HashSet<>();
        for (Object[] row : first.tables().get("members").rows()) {
            assertTrue(emails.add(row[1]));
        }

        // Allowed values only
        for (Object[] row : first.tables().get("cards").rows()) {
            assertTrue(List.of("active", "blocked").contains(row[2]));
        }

        // Reproducible non-date data with the same seed
        assertEquals(first.tables().get("members").rows().get(0)[1],
                second.tables().get("members").rows().get(0)[1]);
    }

    @Test
    void impossibleUniqueAllowedValuesThrows422NamingTableAndColumn() {
        Table orders = new Table("orders", List.of(
                col("order_id", ColumnType.INTEGER, null, true, false, false, null, null),
                col("status", ColumnType.VARCHAR, 20, false, false, true, null,
                        List.of("pending", "shipped", "delivered", "cancelled"))));
        Table items = new Table("items", List.of(
                col("item_id", ColumnType.INTEGER, null, true, false, false, null, null),
                col("order_id", ColumnType.INTEGER, null, false, false, false, "orders.order_id", null)));

        DataGenerator gen = new DataGenerator(42L);
        AppException ex = assertThrows(AppException.class, () -> gen.generate(new TableStructure(List.of(orders, items))));
        assertEquals(422, ex.getStatus().value());
        assertTrue(ex.getErrors().stream().anyMatch(e -> e.contains("orders.status")));
    }

    @Test
    void notNullColumnsNeverReceiveNullWhileNullableColumnsCan() {
        Table patients = new Table("patients", List.of(
                col("patient_id", ColumnType.INTEGER, null, true, false, false, null, null),
                col("gender", ColumnType.VARCHAR, 10, false, false, false, null, List.of("Male", "Female", "Other")),
                col("phone", ColumnType.VARCHAR, 20, false, false, false, null, null),
                col("address", ColumnType.TEXT, null, false, true, false, null, null)));
        Table visits = new Table("visits", List.of(
                col("visit_id", ColumnType.INTEGER, null, true, false, false, null, null),
                col("patient_id", ColumnType.INTEGER, null, false, false, false, "patients.patient_id", null)));

        TableStructure schema = new TableStructure(List.of(patients, visits));
        DataGenerator gen = new DataGenerator(42L);
        GeneratedData data = gen.generate(schema);
        assertTrue(gen.validate(schema, data).isEmpty());

        boolean sawNullAddress = false;
        for (Object[] row : data.tables().get("patients").rows()) {
            assertTrue(row[1] != null && List.of("Male", "Female", "Other").contains(row[1].toString()));
            assertTrue(row[2] != null && !row[2].toString().isBlank());
            if (row[3] == null) {
                sawNullAddress = true;
            }
        }
        assertTrue(sawNullAddress);
    }
}
