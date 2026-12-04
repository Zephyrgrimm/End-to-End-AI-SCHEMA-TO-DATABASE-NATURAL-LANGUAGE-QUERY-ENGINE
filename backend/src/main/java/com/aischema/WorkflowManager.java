package com.aischema;

import com.aischema.databasecreation.DatabaseMain;
import com.aischema.schemacreation.ErrorHandling.AppException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Coordinates the Phase 2 database setup endpoint. */
@RestController
public class WorkflowManager {

    private final DatabaseMain databaseMain;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** Injects DatabaseMain to run schema creation and seeding. */
    public WorkflowManager(DatabaseMain databaseMain) {
        this.databaseMain = databaseMain;
    }

    /**
     * Creates PostgreSQL tables from the frozen schema and seeds them with sample
     * data.
     */
    @PostMapping("/setup-database")
    public Map<String, Object> setupDatabase() {
        if (!running.compareAndSet(false, true)) {
            throw new AppException(HttpStatus.CONFLICT, "Database setup is already running.");
        }
        try {
            var result = databaseMain.setupDatabase();
            return Map.of(
                    "message", "Database created and populated successfully.",
                    "ready_for_phase_3", true,
                    "tables", result.tables());
        } finally {
            running.set(false);
        }
    }
}
