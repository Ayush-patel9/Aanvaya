package dev.releaselens.deployments;

import java.util.Map;
import java.util.UUID;
import dev.releaselens.catalog.ProjectCatalog;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/regression-rules")
class RegressionRulesController {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final ProjectCatalog catalog;

    RegressionRulesController(JdbcClient jdbc, ObjectMapper json, ProjectCatalog catalog) {
        this.jdbc = jdbc;
        this.json = json;
        this.catalog = catalog;
    }

    record Rules(@NotNull @Min(1) @Max(1_000_000_000) Integer minimumRequests,
            @NotNull @DecimalMin("0") @DecimalMax("1") Double errorRateIncrease,
            @NotNull @DecimalMin("0") @DecimalMax("100") Double latencyRelativeIncrease,
            @NotNull @DecimalMin("0") @DecimalMax("3600") Double latencyAbsoluteIncreaseSeconds) {}

    @GetMapping
    Map<String, Object> get(@PathVariable UUID projectId) {
        catalog.requireProject(projectId);
        return jdbc.sql("SELECT rules::text FROM project_regression_rules WHERE project_id = :id")
                .param("id", projectId).query(String.class).optional()
                .<Map<String, Object>>map(rules -> Map.of("source", "PROJECT", "rules", json.readTree(rules)))
                .orElseGet(() -> Map.of("source", "WORKER_DEFAULTS"));
    }

    @PutMapping
    Map<String, Object> put(@PathVariable UUID projectId, @Valid @RequestBody Rules rules) {
        catalog.requireProject(projectId);
        jdbc.sql("""
                INSERT INTO project_regression_rules(project_id, rules) VALUES (:id, CAST(:rules AS jsonb))
                ON CONFLICT (project_id) DO UPDATE SET rules = EXCLUDED.rules
                """).param("id", projectId).param("rules", json.writeValueAsString(rules)).update();
        return Map.of("source", "PROJECT", "rules", rules);
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reset(@PathVariable UUID projectId) {
        catalog.requireProject(projectId);
        jdbc.sql("DELETE FROM project_regression_rules WHERE project_id = :id").param("id", projectId).update();
    }
}
