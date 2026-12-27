package dev.releaselens.pipeline;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Materializes report facts into searchable documents and a project-scoped release graph. */
@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "knowledge")
class KnowledgeWorker {
    private final JdbcClient jdbc;

    KnowledgeWorker(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void index() {
        // Claim, index, and link the batch atomically. Order shared entity upserts consistently.
        jdbc.sql("""
                WITH pending AS (
                    SELECT d.project_id, d.id AS deployment_id, d.service_key, d.environment_key,
                           d.version, d.commit_sha, i.report
                    FROM investigations i JOIN deployments d ON d.id = i.deployment_id
                    WHERE NOT EXISTS (SELECT 1 FROM knowledge_documents k WHERE k.deployment_id = d.id)
                    ORDER BY d.deployed_at, d.id LIMIT 50 FOR UPDATE OF i SKIP LOCKED
                ), documents AS (
                    INSERT INTO knowledge_documents(project_id, deployment_id, title, body)
                    SELECT project_id, deployment_id, service_key || ' ' || version || ' deployment investigation',
                           'Deployment ' || deployment_id || ' of service ' || service_key || ' to ' || environment_key
                           || ' version ' || version || ' commit ' || commit_sha || '. Evidence report: ' || report::text
                    FROM pending ON CONFLICT (deployment_id) DO NOTHING
                ), facts AS (
                    SELECT p.project_id, p.deployment_id, fact.entity_type, fact.entity_key,
                           fact.properties, fact.relation
                    FROM pending p
                    CROSS JOIN LATERAL (VALUES
                        ('deployment', p.deployment_id::text, jsonb_build_object('version', p.version, 'commit', p.commit_sha), NULL),
                        ('service', p.service_key, '{}'::jsonb, 'DEPLOYED_TO_SERVICE'),
                        ('environment', p.environment_key, '{}'::jsonb, 'DEPLOYED_TO_ENVIRONMENT'),
                        ('commit', p.commit_sha, '{}'::jsonb, 'BUILT_FROM')
                    ) fact(entity_type, entity_key, properties, relation)
                ), entities AS (
                    INSERT INTO knowledge_entities(project_id, entity_type, entity_key, properties)
                    SELECT DISTINCT project_id, entity_type, entity_key, properties FROM facts
                    ORDER BY project_id, entity_type, entity_key
                    ON CONFLICT (project_id, entity_type, entity_key)
                    DO UPDATE SET properties = knowledge_entities.properties || EXCLUDED.properties
                    RETURNING project_id, entity_type, entity_key, id
                )
                INSERT INTO knowledge_relations(project_id, source_id, relation, target_id, deployment_id)
                SELECT f.project_id, source.id, f.relation, target.id, f.deployment_id
                FROM facts f
                JOIN entities source ON source.project_id = f.project_id
                    AND source.entity_type = 'deployment' AND source.entity_key = f.deployment_id::text
                JOIN entities target ON target.project_id = f.project_id
                    AND target.entity_type = f.entity_type AND target.entity_key = f.entity_key
                WHERE f.relation IS NOT NULL
                ON CONFLICT DO NOTHING
                """).update();
    }
}
