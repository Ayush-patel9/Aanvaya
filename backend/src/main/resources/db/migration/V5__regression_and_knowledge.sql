ALTER TABLE pipeline_evidence DROP CONSTRAINT pipeline_evidence_kind_check;
ALTER TABLE pipeline_evidence ADD CONSTRAINT pipeline_evidence_kind_check
    CHECK (kind IN ('telemetry', 'changes', 'regression'));

CREATE TABLE knowledge_documents (
    id bigserial PRIMARY KEY,
    project_id uuid NOT NULL REFERENCES projects(id),
    deployment_id uuid NOT NULL REFERENCES deployments(id),
    title text NOT NULL,
    body text NOT NULL,
    search_vector tsvector GENERATED ALWAYS AS (to_tsvector('english', title || ' ' || body)) STORED,
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (deployment_id)
);
CREATE INDEX knowledge_documents_search ON knowledge_documents USING gin(search_vector);
CREATE INDEX knowledge_documents_project ON knowledge_documents(project_id, deployment_id);

CREATE TABLE knowledge_entities (
    id bigserial PRIMARY KEY,
    project_id uuid NOT NULL REFERENCES projects(id),
    entity_type text NOT NULL,
    entity_key text NOT NULL,
    properties jsonb NOT NULL DEFAULT '{}'::jsonb,
    UNIQUE(project_id, entity_type, entity_key)
);
CREATE TABLE knowledge_relations (
    project_id uuid NOT NULL REFERENCES projects(id),
    source_id bigint NOT NULL REFERENCES knowledge_entities(id),
    relation text NOT NULL,
    target_id bigint NOT NULL REFERENCES knowledge_entities(id),
    deployment_id uuid NOT NULL REFERENCES deployments(id),
    properties jsonb NOT NULL DEFAULT '{}'::jsonb,
    PRIMARY KEY(source_id, relation, target_id, deployment_id)
);
CREATE INDEX knowledge_relations_project ON knowledge_relations(project_id, source_id);
