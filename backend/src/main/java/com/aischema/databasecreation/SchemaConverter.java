package com.aischema.databasecreation;

import com.aischema.schemacreation.ErrorHandling.AppException;
import com.aischema.schemacreation.TableStructure;
import com.aischema.schemacreation.Validator;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Loads and re-validates the frozen schema JSON file before database setup. */
@Component
public class SchemaConverter {

    private static final Logger log = LoggerFactory.getLogger(SchemaConverter.class);
    private final String frozenPath;

    /** Injects the frozen schema file path from application.properties. */
    public SchemaConverter(@Value("${schema.frozen-path}") String frozenPath) {
        this.frozenPath = frozenPath;
    }

    /** Reads, parses, and re-validates frozen_schema.json. */
    public TableStructure load() {
        Path path = Path.of(frozenPath);
        if (!Files.exists(path)) {
            throw new AppException(HttpStatus.CONFLICT,
                    "No frozen schema found. Please validate and freeze a schema first.");
        }

        TableStructure schema;
        try {
            schema = TableStructure.fromJson(Files.readString(path, StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("Failed to read or parse frozen schema: {}", e.getMessage());
            throw new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "The frozen schema file is invalid. Please freeze the schema again.",
                    Validator.describeParseError(e));
        }

        List<String> errors = Validator.validateSchema(schema);
        if (!errors.isEmpty()) {
            throw new AppException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "The frozen schema file is invalid. Please freeze the schema again.", errors);
        }
        return schema;
    }
}
