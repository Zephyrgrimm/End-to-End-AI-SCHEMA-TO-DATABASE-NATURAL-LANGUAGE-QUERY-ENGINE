package com.aischema.schemacreation;

import com.aischema.schemacreation.ErrorHandling.AppException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manages the Groq HTTP client and requests structured JSON database schemas.
 */
@Service
public class GroqService {

    private static final Logger log = LoggerFactory.getLogger(GroqService.class);
    private static final URI CHAT_COMPLETIONS_URI = URI.create("https://api.groq.com/openai/v1/chat/completions");

    // Must cover reasoning tokens plus the schema; raise if schemas get truncated.
    private static final int MAX_COMPLETION_TOKENS = 6000;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    // Keep this in sync with TableStructure.java.
    private static final String RESPONSE_SCHEMA_JSON = """
            {
              "type": "object",
              "required": ["tables"],
              "additionalProperties": false,
              "properties": {
                "tables": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "required": ["name", "columns"],
                    "additionalProperties": false,
                    "properties": {
                      "name": { "type": "string" },
                      "columns": {
                        "type": "array",
                        "items": {
                          "type": "object",
                          "required": ["name", "type", "length", "precision", "scale", "primary_key", "nullable", "unique", "foreign_key", "allowed_values"],
                          "additionalProperties": false,
                          "properties": {
                            "name": { "type": "string" },
                            "type": { "type": "string", "enum": ["INTEGER", "BIGINT", "VARCHAR", "TEXT", "NUMERIC", "BOOLEAN", "DATE", "TIMESTAMP"] },
                            "length": { "type": ["integer", "null"] },
                            "precision": { "type": ["integer", "null"] },
                            "scale": { "type": ["integer", "null"] },
                            "primary_key": { "type": "boolean" },
                            "nullable": { "type": "boolean" },
                            "unique": { "type": "boolean" },
                            "foreign_key": { "type": ["string", "null"] },
                            "allowed_values": { "anyOf": [ { "type": "array", "items": { "type": "string" } }, { "type": "null" } ] }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
            """;

    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final String systemPrompt;
    private final JsonNode responseSchemaNode;

    private HttpClient client;

    /**
     * Initializes settings and loads the system prompt from the classpath at startup.
     */
    public GroqService(
            @Value("${groq.api-key}") String apiKey,
            @Value("${groq.model}") String model,
            @Value("${groq.timeout-seconds}") int timeoutSeconds,
            @Value("classpath:system_prompt.txt") Resource systemPromptResource
    ) {
        this.apiKey = apiKey;
        this.model = model;
        this.timeoutSeconds = timeoutSeconds;
        try {
            this.systemPrompt = systemPromptResource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read system_prompt.txt", e);
        }
        this.responseSchemaNode = MAPPER.readTree(RESPONSE_SCHEMA_JSON);
    }

    /** Sends the formatted prompt and any previous errors to Groq and returns raw JSON text. */
    public String generateSchemaJson(String formattedPrompt, List<String> previousErrors) {
        return callStructuredJson(systemPrompt, buildUserContent(formattedPrompt, previousErrors),
                "database_schema", responseSchemaNode);
    }

    /** Sends a system prompt, user message, and strict JSON schema to Groq and returns the content string. */
    public String callStructuredJson(String sysPrompt, String userContent, String schemaName, JsonNode responseSchema) {
        HttpClient activeClient = getOrCreateClient();
        String requestBody = buildRequestBody(sysPrompt, userContent, schemaName, responseSchema);
        HttpRequest request = HttpRequest.newBuilder(CHAT_COMPLETIONS_URI)
                .header("Authorization", "Bearer " + apiKey.trim())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = activeClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Groq API call interrupted: {}", e.getMessage(), e);
            throw new AppException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The AI service is busy or unavailable. Please try again in a moment.");
        } catch (Exception e) {
            log.error("Groq API call failed: {}", e.getMessage(), e);
            throw new AppException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The AI service is busy or unavailable. Please try again in a moment.");
        }

        int status = response.statusCode();
        String respBody = response.body();
        if (status < 200 || status >= 300) {
            String preview = respBody == null ? "" : respBody.substring(0, Math.min(respBody.length(), 500));
            log.error("Groq API returned HTTP {}: {}", status, preview);
            if (status == 401 || status == 403) {
                throw new AppException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "The server's Groq API key was rejected. Please check the .env file.");
            }
            if (status == 429) {
                throw new AppException(HttpStatus.SERVICE_UNAVAILABLE,
                        "The AI service is rate-limited right now. Please wait a minute and try again.");
            }
            throw new AppException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The AI service is busy or unavailable. Please try again in a moment.");
        }

        return extractContent(respBody);
    }

    /**
     * Lazily creates and caches the HttpClient, failing if the API key is missing.
     */
    private synchronized HttpClient getOrCreateClient() {
        if (client != null) {
            return client;
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new AppException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "The server is missing its Groq API key. Please check the .env file.");
        }
        client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                .build();
        return client;
    }

    /**
     * Builds the Chat Completions JSON request body with strict structured output.
     */
    private String buildRequestBody(String sysPrompt, String userContent, String schemaName, JsonNode responseSchema) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(
                Map.of("role", "system", "content", sysPrompt),
                Map.of("role", "user", "content", userContent)
        ));
        body.put("temperature", 0.2);
        body.put("reasoning_effort", "low");
        body.put("max_completion_tokens", MAX_COMPLETION_TOKENS);
        body.put("response_format", Map.of(
                "type", "json_schema",
                "json_schema", Map.of(
                        "name", schemaName,
                        "strict", true,
                        "schema", responseSchema
                )
        ));
        return MAPPER.writeValueAsString(body);
    }

    /**
     * Extracts choices[0].message.content and rejects empty or truncated responses.
     */
    private String extractContent(String respBody) {
        try {
            JsonNode root = MAPPER.readTree(respBody == null ? "" : respBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                log.error("Groq returned no choices for model {}", model);
                throw new AppException(HttpStatus.SERVICE_UNAVAILABLE,
                        "The AI service returned an empty or incomplete response. Please try again.");
            }
            JsonNode firstChoice = choices.get(0);
            String finishReason = firstChoice.path("finish_reason").asString("");
            String content = firstChoice.path("message").path("content").asString(null);
            if ("length".equals(finishReason) || content == null || content.isBlank()) {
                log.error("Groq returned empty or truncated output (finish_reason={}) for model {}", finishReason, model);
                throw new AppException(HttpStatus.SERVICE_UNAVAILABLE,
                        "The AI service returned an empty or incomplete response. Please try again.");
            }
            return content;
        } catch (AppException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to parse Groq response JSON: {}", e.getMessage(), e);
            throw new AppException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The AI service is busy or unavailable. Please try again in a moment.");
        }
    }

    /**
     * Combines the cleaned user prompt with any validation errors from a previous attempt.
     */
    private String buildUserContent(String formattedPrompt, List<String> previousErrors) {
        if (previousErrors == null || previousErrors.isEmpty()) {
            return formattedPrompt;
        }
        return formattedPrompt + "\n\nYour previous attempt had these validation errors. Fix all of them:\n- "
                + String.join("\n- ", previousErrors);
    }
}
