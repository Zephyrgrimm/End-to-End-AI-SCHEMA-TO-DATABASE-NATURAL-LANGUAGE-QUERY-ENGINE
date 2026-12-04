package com.aischema;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Spring Boot entry point for the AI Schema-to-Database application. */
@SpringBootApplication
public class ServerBoot {

    /** Starts the Spring Boot application. */
    public static void main(String[] args) {
        SpringApplication.run(ServerBoot.class, args);
    }
}
