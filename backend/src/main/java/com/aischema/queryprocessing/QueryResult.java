package com.aischema.queryprocessing;

import java.util.List;

/** JSON response returned to the frontend for a natural-language query. */
public record QueryResult(
        List<String> columns,
        List<List<Object>> rows,
        int displayedRows,
        long totalRows,
        boolean truncated,
        String message,
        String generatedSql,
        long llmMs,
        long validationMs,
        long dbMs,
        long otherMs,
        long totalMs) {
}
