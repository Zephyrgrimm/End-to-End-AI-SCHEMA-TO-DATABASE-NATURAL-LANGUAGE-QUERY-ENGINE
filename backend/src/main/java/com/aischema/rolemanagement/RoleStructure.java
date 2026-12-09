package com.aischema.rolemanagement;

import java.util.List;
import java.util.Map;

/** Role definitions and permission structures for Phase 4 Role-Based Access Control. */
public record RoleStructure(List<RoleDefinition> roles) {

    /**
     * Represents one dynamically generated role and its table, column, and row-level permissions.
     */
    public record RoleDefinition(
            String id,
            String name,
            String description,
            String category,
            boolean unrestricted,
            String identityTable,
            String identityColumn,
            Long demoIdentityId,
            List<String> allowedTables,
            Map<String, List<String>> allowedColumns) {}
}
