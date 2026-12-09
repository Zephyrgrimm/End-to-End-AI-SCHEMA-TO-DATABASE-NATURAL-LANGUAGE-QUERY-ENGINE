package com.aischema.rolemanagement;

import com.aischema.databasecreation.SQLConverter;
import com.aischema.databasecreation.SchemaConverter;
import com.aischema.rolemanagement.RoleStructure.RoleDefinition;
import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.GroqService;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.TableStructure.Column;
import com.aischema.schemacreation.TableStructure.Table;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Dynamically generates, validates, and manages demo RBAC roles for the current schema. */
@RestController
public class RoleController {

    private static final Logger log = LoggerFactory.getLogger(RoleController.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNode ROLE_RESPONSE_SCHEMA = MAPPER.readTree("""
            {
              "type": "object",
              "required": ["roles"],
              "additionalProperties": false,
              "properties": {
                "roles": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "required": ["id", "name", "description", "category", "unrestricted", "identity_table", "allowed_tables", "column_restrictions"],
                    "additionalProperties": false,
                    "properties": {
                      "id": { "type": "string" },
                      "name": { "type": "string" },
                      "description": { "type": "string" },
                      "category": { "type": "string", "enum": ["MANAGEMENT", "CLIENT"] },
                      "unrestricted": { "type": "boolean" },
                      "identity_table": { "type": ["string", "null"] },
                      "allowed_tables": { "type": "array", "items": { "type": "string" } },
                      "column_restrictions": {
                        "type": "array",
                        "items": {
                          "type": "object",
                          "required": ["table", "allowed_columns"],
                          "additionalProperties": false,
                          "properties": {
                            "table": { "type": "string" },
                            "allowed_columns": { "type": "array", "items": { "type": "string" } }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
            """);

    private final GroqService groqService;
    private final SchemaConverter schemaConverter;
    private final JdbcTemplate jdbcTemplate;
    private final Map<String, Long> configuredDemoIds;

    private TableStructure cachedSchema;
    private List<RoleDefinition> cachedRoles = List.of();
    private String selectedRoleId = "admin";

    public record SelectRoleRequest(@JsonProperty("roleId") String roleId) {}

    /** Injects GroqService, SchemaConverter, JdbcTemplate, and optional demo identity overrides. */
    public RoleController(
            GroqService groqService,
            SchemaConverter schemaConverter,
            JdbcTemplate jdbcTemplate,
            @Value("${phase4.demo-identities:}") String demoIdentitiesConfig) {
        this.groqService = groqService;
        this.schemaConverter = schemaConverter;
        this.jdbcTemplate = jdbcTemplate;
        this.configuredDemoIds = parseDemoIdentities(demoIdentitiesConfig);
    }

    /** Returns the active roles (generating them dynamically if needed) and the selected role ID. */
    @GetMapping("/roles")
    public synchronized Map<String, Object> getRoles() {
        TableStructure schema = schemaConverter.load();
        ensureRolesInitialized(schema, false);
        return Map.of("roles", cachedRoles, "selectedRoleId", selectedRoleId);
    }

    /** Forces fresh dynamic role generation for the current frozen schema without recreating DB data. */
    @PostMapping("/roles/generate")
    public synchronized Map<String, Object> generateRoles() {
        TableStructure schema = schemaConverter.load();
        ensureRolesInitialized(schema, true);
        return Map.of("roles", cachedRoles, "selectedRoleId", selectedRoleId);
    }

    /** Validates and switches the active role without touching database tables or Faker data. */
    @PostMapping("/roles/select")
    public synchronized Map<String, Object> selectRole(@RequestBody SelectRoleRequest request) {
        TableStructure schema = schemaConverter.load();
        ensureRolesInitialized(schema, false);
        String requestedId = request == null ? null : request.roleId();
        RoleDefinition valid = requireValidRole(requestedId, schema);
        this.selectedRoleId = valid.id();
        return Map.of("selectedRoleId", valid.id(), "role", valid);
    }

    /** Resolves and validates a role ID against the current schema's generated roles. */
    public synchronized RoleDefinition requireValidRole(String roleId, TableStructure schema) {
        ensureRolesInitialized(schema, false);
        String target = (roleId == null || roleId.isBlank()) ? selectedRoleId : roleId.trim();
        for (RoleDefinition role : cachedRoles) {
            if (role.id().equals(target)) {
                verifyDemoIdentityStillExists(role);
                return role;
            }
        }
        throw new AppException(HttpStatus.BAD_REQUEST, "Invalid or unknown role '" + target + "'.");
    }

    private void ensureRolesInitialized(TableStructure schema, boolean forceRegenerate) {
        if (!forceRegenerate && schema.equals(cachedSchema) && !cachedRoles.isEmpty()) {
            return;
        }
        List<RoleDefinition> generated = generateAndValidateRoles(schema);
        this.cachedRoles = List.copyOf(generated);
        this.cachedSchema = schema;
        if (cachedRoles.stream().noneMatch(r -> r.id().equals(selectedRoleId))) {
            this.selectedRoleId = "admin";
        }
    }

    private List<RoleDefinition> generateAndValidateRoles(TableStructure schema) {
        List<String> allTables = schema.tables().stream().map(Table::name).toList();
        RoleDefinition admin = new RoleDefinition(
                "admin",
                "Admin",
                "Top-level management with unrestricted read access to all tables, rows, and columns.",
                "ADMIN",
                true,
                null,
                null,
                null,
                allTables,
                Map.of());

        List<RoleDefinition> result = new ArrayList<>();
        result.add(admin);

        String systemPrompt = """
                You design Role-Based Access Control (RBAC) roles for a PostgreSQL database application.
                Rules:
                - Generate at least 3 domain-appropriate roles (do NOT include Admin; Admin is added automatically).
                - Include at least 1 MANAGEMENT role (e.g. operational staff with broad read access) and CLIENT roles for end-users/entities present in the schema.
                - For CLIENT roles (unrestricted=false), set "identity_table" to the exact table representing that user/entity (e.g. members, authors, patients, customers) and include all schema tables reachable from it via foreign keys in "allowed_tables".
                - For unrestricted MANAGEMENT roles (unrestricted=true), set "identity_table" to null and include relevant tables in "allowed_tables".
                - Use only exact table and column names from the schema below.
                - Use snake_case for "id".

                Schema:
                %s""".formatted(formatSchemaForPrompt(schema));

        String rawJson = groqService.callStructuredJson(
                systemPrompt,
                "Generate appropriate RBAC roles and permissions for this database.",
                "rbac_roles",
                ROLE_RESPONSE_SCHEMA);

        JsonNode root;
        try {
            root = MAPPER.readTree(rawJson);
        } catch (Exception e) {
            throw new AppException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to parse generated roles.");
        }

        Map<String, Table> tableMap = new HashMap<>();
        for (Table t : schema.tables()) {
            tableMap.put(t.name(), t);
        }

        Set<String> seenIds = new HashSet<>(Set.of("admin"));
        for (JsonNode node : root.path("roles")) {
            String rawId = node.path("id").asString("").trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
            if (rawId.isBlank() || !seenIds.add(rawId)) {
                continue;
            }
            String name = node.path("name").asString(rawId).trim();
            String desc = node.path("description").asString("").trim();
            String category = node.path("category").asString("CLIENT").toUpperCase(Locale.ROOT);
            boolean unrestricted = node.path("unrestricted").asBoolean(false);
            String identityTable = node.path("identity_table").asString(null);
            if (identityTable != null && identityTable.isBlank()) {
                identityTable = null;
            }

            List<String> validAllowedTables = new ArrayList<>();
            for (JsonNode tNode : node.path("allowed_tables")) {
                String tName = tNode.asString("");
                if (tableMap.containsKey(tName) && !validAllowedTables.contains(tName)) {
                    validAllowedTables.add(tName);
                }
            }

            Map<String, List<String>> colRestrictions = new LinkedHashMap<>();
            for (JsonNode cr : node.path("column_restrictions")) {
                String tName = cr.path("table").asString("");
                Table tbl = tableMap.get(tName);
                if (tbl == null) {
                    continue;
                }
                Set<String> validCols = new HashSet<>();
                for (Column c : tbl.columns()) {
                    validCols.add(c.name());
                }
                List<String> allowedCols = new ArrayList<>();
                for (JsonNode cNode : cr.path("allowed_columns")) {
                    String colName = cNode.asString("");
                    if (validCols.contains(colName) && !allowedCols.contains(colName)) {
                        allowedCols.add(colName);
                    }
                }
                if (!allowedCols.isEmpty()) {
                    colRestrictions.put(tName, allowedCols);
                }
            }

            if (unrestricted) {
                if (validAllowedTables.isEmpty()) {
                    validAllowedTables.addAll(allTables);
                }
                result.add(new RoleDefinition(rawId, name, desc, category, true,
                        null, null, null, List.copyOf(validAllowedTables), Map.copyOf(colRestrictions)));
                continue;
            }

            // Scoped / CLIENT role: must resolve a real identity table, PK, and existing demo ID.
            Table idTbl = identityTable == null ? null : tableMap.get(identityTable);
            String pkCol = idTbl == null ? null : findPrimaryKey(idTbl);
            if (idTbl == null || pkCol == null) {
                log.warn("Skipping scoped role '{}' because identity_table '{}' is invalid.", rawId, identityTable);
                continue;
            }

            Set<String> reachable = findReachableTables(schema, identityTable);
            List<String> scopedTables = new ArrayList<>();
            for (String t : validAllowedTables) {
                if (reachable.contains(t) && !scopedTables.contains(t)) {
                    scopedTables.add(t);
                }
            }
            if (!scopedTables.contains(identityTable)) {
                scopedTables.add(0, identityTable);
            }
            // Ensure all reachable related tables are accessible through valid relationships if LLM omitted any.
            for (String r : reachable) {
                if (!scopedTables.contains(r)) {
                    scopedTables.add(r);
                }
            }

            Long demoId = resolveDemoIdentityId(rawId, identityTable, pkCol);
            result.add(new RoleDefinition(rawId, name, desc, category, false,
                    identityTable, pkCol, demoId, List.copyOf(scopedTables), Map.copyOf(colRestrictions)));
        }

        return result;
    }

    private Long resolveDemoIdentityId(String roleId, String identityTable, String pkCol) {
        Long configured = configuredDemoIds.containsKey(roleId)
                ? configuredDemoIds.get(roleId)
                : configuredDemoIds.get(identityTable);

        String quotedTbl = SQLConverter.quote(SQLConverter.SCHEMA_NAME) + "." + SQLConverter.quote(identityTable);
        String quotedPk = SQLConverter.quote(pkCol);

        try {
            if (configured != null) {
                Integer count = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM " + quotedTbl + " WHERE " + quotedPk + " = ?",
                        Integer.class, configured);
                if (count == null || count == 0) {
                    throw new AppException(HttpStatus.CONFLICT,
                            "Configured demo identity ID " + configured + " does not exist in " + identityTable + ".");
                }
                return configured;
            }

            List<Long> ids = jdbcTemplate.queryForList(
                    "SELECT " + quotedPk + " FROM " + quotedTbl + " ORDER BY " + quotedPk + " LIMIT 3",
                    Long.class);
            if (ids.isEmpty()) {
                throw new AppException(HttpStatus.CONFLICT,
                        "Cannot assign demo identity for role '" + roleId + "' because table '" + identityTable + "' is empty.");
            }
            return ids.get(ids.size() >= 3 ? 2 : 0);
        } catch (AppException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Could not verify demo identity for {}.{}: {}", identityTable, pkCol, e.getMessage());
            throw new AppException(HttpStatus.CONFLICT,
                    "Database not set up yet. Please run database setup before generating roles.");
        }
    }

    private void verifyDemoIdentityStillExists(RoleDefinition role) {
        if (role.unrestricted() || role.identityTable() == null || role.identityColumn() == null || role.demoIdentityId() == null) {
            return;
        }
        String quotedTbl = SQLConverter.quote(SQLConverter.SCHEMA_NAME) + "." + SQLConverter.quote(role.identityTable());
        String quotedPk = SQLConverter.quote(role.identityColumn());
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + quotedTbl + " WHERE " + quotedPk + " = ?",
                    Integer.class, role.demoIdentityId());
            if (count == null || count == 0) {
                throw new AppException(HttpStatus.CONFLICT,
                        "Demo identity " + role.demoIdentityId() + " no longer exists in '" + role.identityTable() + "'.");
            }
        } catch (AppException e) {
            throw e;
        } catch (Exception e) {
            throw new AppException(HttpStatus.CONFLICT,
                    "Database not set up yet or PostgreSQL is unavailable.");
        }
    }

    private static Set<String> findReachableTables(TableStructure schema, String startTable) {
        Map<String, Set<String>> adj = new HashMap<>();
        for (Table t : schema.tables()) {
            adj.putIfAbsent(t.name(), new LinkedHashSet<>());
            for (Column c : t.columns()) {
                if (c.foreignKey() != null) {
                    String parent = c.foreignKey().split("\\.", -1)[0];
                    adj.computeIfAbsent(t.name(), k -> new LinkedHashSet<>()).add(parent);
                    adj.computeIfAbsent(parent, k -> new LinkedHashSet<>()).add(t.name());
                }
            }
        }
        Set<String> visited = new LinkedHashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        visited.add(startTable);
        queue.add(startTable);
        while (!queue.isEmpty()) {
            String curr = queue.poll();
            for (String next : adj.getOrDefault(curr, Set.of())) {
                if (visited.add(next)) {
                    queue.add(next);
                }
            }
        }
        return visited;
    }

    private static String findPrimaryKey(Table table) {
        for (Column c : table.columns()) {
            if (Boolean.TRUE.equals(c.primaryKey())) {
                return c.name();
            }
        }
        return null;
    }

    private static String formatSchemaForPrompt(TableStructure schema) {
        StringBuilder sb = new StringBuilder();
        for (Table t : schema.tables()) {
            List<String> cols = new ArrayList<>();
            for (Column c : t.columns()) {
                String s = c.name() + " " + c.type().name();
                if (Boolean.TRUE.equals(c.primaryKey())) s += " PK";
                if (c.foreignKey() != null) s += " -> " + c.foreignKey();
                cols.add(s);
            }
            sb.append(t.name()).append(" (").append(String.join(", ", cols)).append(")\n");
        }
        return sb.toString();
    }

    private static Map<String, Long> parseDemoIdentities(String raw) {
        Map<String, Long> map = new HashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String entry : raw.split(",")) {
            String[] kv = entry.trim().split(":");
            if (kv.length == 2) {
                try {
                    map.put(kv[0].trim().toLowerCase(Locale.ROOT), Long.parseLong(kv[1].trim()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return map;
    }
}
