package com.aischema;

import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Manages the Google Gemini client and requests structured JSON database schemas.
 */
@Service
public class GeminiService {

    private static final Logger log = LoggerFactory.getLogger(GeminiService.class);

    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final String systemPrompt;
    private final Schema responseSchema;

    private Client client;

    /**
     * Initializes settings and loads the system prompt once at startup (without requiring an API key yet).
     */
    public GeminiService(
            @Value("${gemini.api-key:}") String apiKey,
            @Value("${gemini.model:gemini-3.5-flash}") String model,
            @Value("${gemini.timeout-seconds:30}") int timeoutSeconds
    ) {
        this.apiKey = apiKey;
        this.model = model;
        this.timeoutSeconds = timeoutSeconds;
        this.systemPrompt = loadSystemPrompt();
        this.responseSchema = buildResponseSchema();
    }

    /**
     * Sends the formatted prompt (and any previous validation errors) to Gemini and returns raw JSON text.
     */
    public String generateSchemaJson(String formattedPrompt, List<String> previousErrors) {
        Client activeClient = getOrCreateClient();
        String userContent = buildUserContent(formattedPrompt, previousErrors);

        GenerateContentConfig config = GenerateContentConfig.builder()
                .systemInstruction(Content.fromParts(Part.fromText(systemPrompt)))
                .responseMimeType("application/json")
                .responseSchema(responseSchema)
                .temperature(0.2f)
                .httpOptions(HttpOptions.builder().timeout(timeoutSeconds * 1000).build())
                .build();

        try {
            GenerateContentResponse response = activeClient.models.generateContent(model, userContent, config);
            String text = response == null ? null : response.text();
            if (text == null || text.isBlank()) {
                log.error("Gemini returned an empty response for model {}", model);
                throw new ErrorHandling.GeminiCallError("The AI service returned an empty response. Please try again.");
            }
            return text;
        } catch (ErrorHandling.GeminiCallError e) {
            throw e;
        } catch (Exception e) {
            log.error("Gemini API call failed: {}", e.getMessage(), e);
            throw new ErrorHandling.GeminiCallError("The AI service is busy or unavailable. Please try again in a moment.");
        }
    }

    /**
     * Lazily creates and caches the Gemini client, failing with a friendly ConfigError if the key is missing.
     */
    private synchronized Client getOrCreateClient() {
        if (client != null) {
            return client;
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new ErrorHandling.ConfigError(
                    "The server is missing its Gemini API key. Please check the .env file."
            );
        }
        client = Client.builder().apiKey(apiKey.trim()).build();
        return client;
    }

    /**
     * Loads system_prompt.txt from the classpath once during service construction.
     */
    private String loadSystemPrompt() {
        try (InputStream stream = getClass().getResourceAsStream("/system_prompt.txt")) {
            if (stream == null) {
                throw new IllegalStateException("system_prompt.txt not found on classpath");
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read system_prompt.txt", e);
        }
    }

    /**
     * Combines the cleaned user prompt with any validation errors from a previous attempt.
     */
    private String buildUserContent(String formattedPrompt, List<String> previousErrors) {
        if (previousErrors == null || previousErrors.isEmpty()) {
            return formattedPrompt;
        }
        StringBuilder sb = new StringBuilder(formattedPrompt);
        sb.append("\n\nYour previous attempt had these validation errors. Fix all of them:");
        for (String error : previousErrors) {
            sb.append("\n- ").append(error);
        }
        return sb.toString();
    }

    /**
     * Builds the structured-output JSON schema passed to Gemini.
     */
    // Keep this in sync with SchemaDefinition.java.
    private Schema buildResponseSchema() {
        Map<String, Schema> columnProps = new LinkedHashMap<>();
        columnProps.put("name", Schema.builder().type(Type.Known.STRING).build());
        columnProps.put("type", Schema.builder()
                .type(Type.Known.STRING)
                .enum_("INTEGER", "BIGINT", "VARCHAR", "TEXT", "NUMERIC", "BOOLEAN", "DATE", "TIMESTAMP")
                .build());
        columnProps.put("length", Schema.builder().type(Type.Known.INTEGER).nullable(true).build());
        columnProps.put("precision", Schema.builder().type(Type.Known.INTEGER).nullable(true).build());
        columnProps.put("scale", Schema.builder().type(Type.Known.INTEGER).nullable(true).build());
        columnProps.put("primary_key", Schema.builder().type(Type.Known.BOOLEAN).build());
        columnProps.put("nullable", Schema.builder().type(Type.Known.BOOLEAN).build());
        columnProps.put("unique", Schema.builder().type(Type.Known.BOOLEAN).build());
        columnProps.put("foreign_key", Schema.builder().type(Type.Known.STRING).nullable(true).build());
        columnProps.put("allowed_values", Schema.builder()
                .type(Type.Known.ARRAY)
                .items(Schema.builder().type(Type.Known.STRING).build())
                .nullable(true)
                .build());

        Schema columnSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(columnProps)
                .propertyOrdering(
                        "name", "type", "length", "precision", "scale",
                        "primary_key", "nullable", "unique", "foreign_key", "allowed_values"
                )
                .required(
                        "name", "type", "length", "precision", "scale",
                        "primary_key", "nullable", "unique", "foreign_key", "allowed_values"
                )
                .build();

        Map<String, Schema> tableProps = new LinkedHashMap<>();
        tableProps.put("name", Schema.builder().type(Type.Known.STRING).build());
        tableProps.put("columns", Schema.builder().type(Type.Known.ARRAY).items(columnSchema).build());

        Schema tableSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(tableProps)
                .propertyOrdering("name", "columns")
                .required("name", "columns")
                .build();

        Map<String, Schema> rootProps = new LinkedHashMap<>();
        rootProps.put("tables", Schema.builder().type(Type.Known.ARRAY).items(tableSchema).build());

        return Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(rootProps)
                .propertyOrdering("tables")
                .required("tables")
                .build();
    }
}
