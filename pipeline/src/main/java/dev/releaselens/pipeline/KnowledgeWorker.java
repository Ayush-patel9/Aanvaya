package dev.releaselens.pipeline;

import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Materializes report facts into searchable documents and a project-scoped release graph. */
@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "knowledge")
class KnowledgeWorker {
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    KnowledgeWorker(JdbcClient jdbc, TransactionTemplate tx, ObjectMapper json) {
        this.jdbc = jdbc; this.tx = tx; this.json = json;
    }

    record Row(UUID project, UUID deployment, String service, String environment, String version,
            String sha, String report) {}

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void index() {
        for (int n = 0; n < 50; n++) {
            Boolean done = tx.execute(s -> indexOne());
            if (!Boolean.TRUE.equals(done)) return;
        }
    }

    private boolean indexOne() {
        var row = jdbc.sql("""
                SELECT d.project_id AS project, d.id AS deployment, d.service_key AS service,
                       d.environment_key AS environment, d.version, d.commit_sha AS sha, i.report::text AS report
                FROM investigations i JOIN deployments d ON d.id=i.deployment_id
                WHERE NOT EXISTS (SELECT 1 FROM knowledge_documents k WHERE k.deployment_id=d.id)
                ORDER BY d.deployed_at LIMIT 1 FOR UPDATE OF i SKIP LOCKED
                """).query(Row.class).optional();
        if (row.isEmpty()) return false;
        Row r = row.orElseThrow();
        String title = r.service() + " " + r.version() + " deployment investigation";
        String body = "Deployment " + r.deployment() + " of service " + r.service() + " to " + r.environment()
                + " version " + r.version() + " commit " + r.sha() + ". Evidence report: " + r.report();
        jdbc.sql("INSERT INTO knowledge_documents(project_id,deployment_id,title,body) VALUES(:p,:d,:t,:b) ON CONFLICT(deployment_id) DO NOTHING")
                .param("p", r.project()).param("d", r.deployment()).param("t", title).param("b", body).update();
        long deployment = entity(r.project(), "deployment", r.deployment().toString(), Map.of("version", r.version(), "commit", r.sha()));
        long service = entity(r.project(), "service", r.service(), Map.of());
        long environment = entity(r.project(), "environment", r.environment(), Map.of());
        relation(r.project(), deployment, "DEPLOYED_TO_SERVICE", service, r.deployment());
        relation(r.project(), deployment, "DEPLOYED_TO_ENVIRONMENT", environment, r.deployment());
        if (r.sha() != null && !r.sha().isBlank()) {
            long commit = entity(r.project(), "commit", r.sha(), Map.of());
            relation(r.project(), deployment, "BUILT_FROM", commit, r.deployment());
        }
        return true;
    }

    private long entity(UUID project, String type, String key, Map<String, String> properties) {
        return jdbc.sql("""
                INSERT INTO knowledge_entities(project_id,entity_type,entity_key,properties)
                VALUES(:p,:t,:k,CAST(:props AS jsonb)) ON CONFLICT(project_id,entity_type,entity_key)
                DO UPDATE SET properties=knowledge_entities.properties || EXCLUDED.properties RETURNING id
                """).param("p", project).param("t", type).param("k", key)
                .param("props", json.writeValueAsString(properties))
                .query(Long.class).single();
    }
    private void relation(UUID project, long source, String kind, long target, UUID deployment) {
        jdbc.sql("INSERT INTO knowledge_relations(project_id,source_id,relation,target_id,deployment_id) VALUES(:p,:s,:r,:t,:d) ON CONFLICT DO NOTHING")
                .param("p", project).param("s", source).param("r", kind).param("t", target).param("d", deployment).update();
    }
}
