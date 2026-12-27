package dev.releaselens.deployments;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import dev.releaselens.PageResponse;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@RestController
class KnowledgeController {
    private final JdbcClient jdbc;
    KnowledgeController(JdbcClient jdbc) { this.jdbc = jdbc; }

    @GetMapping("/api/v1/knowledge/search")
    ResponseEntity<List<Map<String, Object>>> search(@RequestParam UUID projectId, @RequestParam String q,
            @RequestParam(defaultValue = "8") int limit, @RequestParam(defaultValue = "0") int offset) {
        if (q.isBlank() || q.length() > 500 || limit < 1 || limit > 20 || offset < 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Query must be 1–500 characters, limit 1–20, and offset nonnegative");
        var matches = jdbc.sql("""
                SELECT deployment_id AS "deploymentId", title, body,
                       ts_rank(search_vector, plainto_tsquery('english', :q)) AS score
                FROM knowledge_documents WHERE project_id=:p
                  AND search_vector @@ plainto_tsquery('english', :q)
                ORDER BY score DESC, deployment_id LIMIT :lim OFFSET :offset
                """).param("p", projectId).param("q", q).param("lim", limit + 1).param("offset", offset)
                .query().listOfRows();
        return PageResponse.of(matches, limit);
    }

    @GetMapping("/api/v1/knowledge/graph")
    ResponseEntity<Map<String, Object>> graph(@RequestParam UUID projectId,
            @RequestParam(defaultValue = "100") int limit, @RequestParam(defaultValue = "0") int offset) {
        if (limit < 1 || limit > 500 || offset < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Limit must be 1–500 and offset nonnegative");
        }
        var page = jdbc.sql("""
                SELECT id, entity_type AS type, entity_key AS key, properties
                FROM knowledge_entities WHERE project_id = :p ORDER BY id LIMIT :n OFFSET :offset
                """).param("p", projectId).param("n", limit + 1).param("offset", offset).query().listOfRows();
        boolean hasMore = page.size() > limit;
        var nodes = hasMore ? page.subList(0, limit) : page;
        if (nodes.isEmpty()) {
            return ResponseEntity.ok().header("X-Has-More", "false")
                    .body(Map.of("projectId", projectId, "nodes", nodes, "edges", List.of()));
        }
        var nodeIds = nodes.stream().map(node -> node.get("id")).toList();
        var edges = jdbc.sql("""
                SELECT source_id AS source, relation, target_id AS target, deployment_id AS "deploymentId"
                FROM knowledge_relations WHERE project_id = :p
                  AND source_id IN (:nodeIds) AND target_id IN (:nodeIds)
                ORDER BY deployment_id DESC, source_id, relation, target_id LIMIT :n
                """).param("p", projectId).param("nodeIds", nodeIds).param("n", limit * 3).query().listOfRows();
        return ResponseEntity.ok().header("X-Has-More", Boolean.toString(hasMore))
                .body(Map.of("projectId", projectId, "nodes", nodes, "edges", edges));
    }
}
