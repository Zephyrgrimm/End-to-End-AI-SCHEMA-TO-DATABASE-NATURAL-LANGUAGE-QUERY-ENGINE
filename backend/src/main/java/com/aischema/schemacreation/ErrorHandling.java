package com.aischema.schemacreation;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Unified application exception and global REST error handler. */
public class ErrorHandling {

    private static final Logger log = LoggerFactory.getLogger(ErrorHandling.class);

    /** Runtime exception carrying an HTTP status, friendly message, and optional error list. */
    public static class AppException extends RuntimeException {
        private final HttpStatus status;
        private final List<String> errors;

        public AppException(HttpStatus status, String message) { this(status, message, null); }

        public AppException(HttpStatus status, String message, List<String> errors) {
            super(message);
            this.status = status;
            this.errors = errors == null ? null : List.copyOf(errors);
        }

        public HttpStatus getStatus() { return status; }
        public List<String> getErrors() { return errors; }
    }

    /** Consistent JSON error payload returned to the frontend. */
    public record ErrorResponse(@JsonProperty("detail") String detail, @JsonProperty("errors") List<String> errors) {}

    /** Converts exceptions into friendly JSON HTTP responses without leaking internals. */
    @RestControllerAdvice
    public static class GlobalExceptionHandler {

        @ExceptionHandler(AppException.class)
        public ResponseEntity<ErrorResponse> handleAppException(AppException ex) {
            return ResponseEntity.status(ex.getStatus()).body(new ErrorResponse(ex.getMessage(), ex.getErrors()));
        }

        @ExceptionHandler(HttpMessageNotReadableException.class)
        public ResponseEntity<ErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex) {
            log.warn("Received unreadable request body: {}", ex.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new ErrorResponse("Invalid request body. Please send valid JSON.", null));
        }

        @ExceptionHandler(Exception.class)
        public ResponseEntity<ErrorResponse> handleUnexpectedError(Exception ex) {
            log.error("Unexpected server error", ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new ErrorResponse("Something went wrong on the server. Please try again.", null));
        }
    }
}
