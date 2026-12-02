package com.aischema;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Custom exceptions and global REST error handler that returns friendly JSON errors.
 */
public class ErrorHandling {

    private static final Logger log = LoggerFactory.getLogger(ErrorHandling.class);

    /**
     * Thrown when the user's plain-English prompt is missing, too short, or too long.
     */
    public static class InputError extends RuntimeException {
        public InputError(String message) {
            super(message);
        }
    }

    /**
     * Thrown when a generated or edited schema fails validation.
     */
    public static class SchemaValidationError extends RuntimeException {
        private final List<String> errors;

        public SchemaValidationError(String message, List<String> errors) {
            super(message);
            this.errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public List<String> getErrors() {
            return errors;
        }
    }

    /**
     * Thrown when required server configuration (such as the Gemini API key) is missing.
     */
    public static class ConfigError extends RuntimeException {
        public ConfigError(String message) {
            super(message);
        }
    }

    /**
     * Thrown when calling the Gemini API fails due to network, quota, timeout, or empty output.
     */
    public static class GeminiCallError extends RuntimeException {
        public GeminiCallError(String message) {
            super(message);
        }
    }

    /**
     * Consistent JSON error payload returned to the frontend.
     */
    public record ErrorResponse(
            @JsonProperty("detail") String detail,
            @JsonProperty("errors") List<String> errors
    ) {
    }

    /**
     * Converts application and unexpected exceptions into friendly HTTP responses.
     */
    @RestControllerAdvice
    public static class GlobalExceptionHandler {

        /**
         * Handles prompt length/content errors (HTTP 400).
         */
        @ExceptionHandler(InputError.class)
        public ResponseEntity<ErrorResponse> handleInputError(InputError ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new ErrorResponse(ex.getMessage(), null));
        }

        /**
         * Handles missing or malformed JSON request bodies (HTTP 400).
         */
        @ExceptionHandler(HttpMessageNotReadableException.class)
        public ResponseEntity<ErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex) {
            log.warn("Received unreadable request body: {}", ex.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new ErrorResponse("Invalid request body. Please send valid JSON.", null));
        }

        /**
         * Handles schema validation failures with the list of specific errors (HTTP 422).
         */
        @ExceptionHandler(SchemaValidationError.class)
        public ResponseEntity<ErrorResponse> handleValidationError(SchemaValidationError ex) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                    .body(new ErrorResponse(ex.getMessage(), ex.getErrors()));
        }

        /**
         * Handles missing server configuration such as the API key (HTTP 500).
         */
        @ExceptionHandler(ConfigError.class)
        public ResponseEntity<ErrorResponse> handleConfigError(ConfigError ex) {
            log.error("Configuration error: {}", ex.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new ErrorResponse(ex.getMessage(), null));
        }

        /**
         * Handles Gemini API failures without leaking SDK internals (HTTP 503).
         */
        @ExceptionHandler(GeminiCallError.class)
        public ResponseEntity<ErrorResponse> handleGeminiError(GeminiCallError ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new ErrorResponse(ex.getMessage(), null));
        }

        /**
         * Catches any unexpected server exception and returns a generic message (HTTP 500).
         */
        @ExceptionHandler(Exception.class)
        public ResponseEntity<ErrorResponse> handleUnexpectedError(Exception ex) {
            log.error("Unexpected server error", ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new ErrorResponse("Something went wrong on the server. Please try again.", null));
        }
    }
}
