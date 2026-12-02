package com.aischema;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Boot entry point for the Phase 1 Prompt-to-Schema Generator.
 */
@SpringBootApplication
public class SchemaApplication {

    /**
     * Starts the Spring Boot application.
     */
    public static void main(String[] args) {
        SpringApplication.run(SchemaApplication.class, args);
    }
}
