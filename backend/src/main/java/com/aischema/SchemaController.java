package com.aischema;

import com.aischema.ErrorHandling.AppException;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints and workflow coordinator for generating and freezing database schemas.
 */
@RestController
public class SchemaController {

    private static final Logger log = LoggerFactory.getLogger(SchemaController.class);

    private final GeminiService geminiService;
    private final int maxRetries;
    private final String frozenPath;

    /**
     * Injects GeminiService and configuration values from application.properties.
     */
    public SchemaController(
            GeminiService geminiService,
            @Value("${gemini.max-retries}") int maxRetries,
            @Value("${schema.frozen-path}") String frozenPath
    ) {
        this.geminiService = geminiService;
        this.maxRetries = maxRetries;
        this.frozenPath = frozenPath;
    }

    public record GenerateRequest(@JsonProperty("prompt") String prompt) {}

    public record FreezeRequest(@JsonProperty("schema_data") Map<String, Object> schemaData) {}

    /**
     * Cleans the prompt, calls Gemini, validates the schema, and retries on errors.
     */
    public SchemaDefinition runSchemaGeneration(String userPrompt) {
        String formatted = Validator.cleanInput(userPrompt);
        List<String> previousErrors = null;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            String rawJson = geminiService.generateSchemaJson(formatted, previousErrors);

            SchemaDefinition schema;
            try {
                schema = SchemaDefinition.fromJson(rawJson);
            } catch (Exception e) {
                log.warn("Attempt {} produced unparseable JSON: {}", attempt + 1, e.getMessage());
                previousErrors = Validator.describeParseError(e);
                continue;
            }

            List<String> errors = Validator.validateSchema(schema);
            if (errors.isEmpty()) {
                return schema.clearUnusedSizes();
            }
            previousErrors = errors;
        }

        throw new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                "We couldn't generate a valid schema for that description. Please try rephrasing it with a bit more detail.",
                previousErrors);
    }

    /**
     * Re-validates the edited schema, clears unused size fields, and writes frozen_schema.json.
     */
    public void freezeSchema(Map<String, Object> schemaData) {
        if (schemaData == null) {
            throw new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "Schema data is missing.", List.of("Request body must include 'schema_data'."));
        }

        SchemaDefinition schema;
        try {
            schema = SchemaDefinition.fromMap(schemaData);
        } catch (Exception e) {
            log.warn("Failed to parse edited schema: {}", e.getMessage());
            throw new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "The schema has formatting or field errors.", Validator.describeParseError(e));
        }

        List<String> errors = Validator.validateSchema(schema);
        if (!errors.isEmpty()) {
            throw new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "The schema failed validation. Please fix the errors below and try again.", errors);
        }

        SchemaDefinition cleaned = schema.clearUnusedSizes();
        try {
            Path target = Path.of(frozenPath);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, cleaned.toPrettyJson() + System.lineSeparator(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Could not save frozen schema file.", e);
        }
    }

    /**
     * Generates and validates a schema from a plain-English description.
     */
    @PostMapping("/generate-schema")
    public Map<String, Object> generateSchema(@RequestBody GenerateRequest request) {
        return Map.of("schema", runSchemaGeneration(request.prompt()));
    }

    /**
     * Validates an edited schema and saves it to the frozen schema file.
     */
    @PostMapping("/freeze-schema")
    public Map<String, String> freezeSchemaEndpoint(@RequestBody FreezeRequest request) {
        freezeSchema(request.schemaData());
        return Map.of("message", "Schema frozen successfully.");
    }
}
