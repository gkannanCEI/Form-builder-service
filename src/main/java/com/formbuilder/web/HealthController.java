package com.formbuilder.web;

import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    private final JdbcTemplate formsJdbc;
    private final JdbcTemplate grantsJdbc;

    public HealthController(@Qualifier("formsDataSource") DataSource formsDataSource,
                            @Qualifier("grantsDataSource") DataSource grantsDataSource) {
        this.formsJdbc = new JdbcTemplate(formsDataSource);
        this.grantsJdbc = new JdbcTemplate(grantsDataSource);
    }

    /** GET / */
    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", "Server is running");
        return body;
    }

    /** GET /api/test - verifies both database connections. */
    @GetMapping("/api/test")
    public ResponseEntity<Map<String, Object>> test() {
        Map<String, Object> body = new LinkedHashMap<>();
        try {
            formsJdbc.queryForObject("SELECT 1", Integer.class);
            grantsJdbc.queryForObject("SELECT 1", Integer.class);
            body.put("success", true);
            body.put("message",
                    "Database connections (forms_db and grants-dpp) have been established successfully.");
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            body.put("success", false);
            body.put("error", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
        }
    }
}
