CREATE TABLE project_regression_rules (
    project_id uuid PRIMARY KEY REFERENCES projects(id),
    rules jsonb NOT NULL
);

ALTER TABLE pipeline_runs
    ADD COLUMN regression_rules jsonb,
    ADD COLUMN kafka_partition integer,
    ADD COLUMN kafka_offset bigint,
    ADD COLUMN consumed_at timestamptz;

CREATE TABLE investigation_briefs (
    deployment_id uuid PRIMARY KEY REFERENCES investigations(deployment_id),
    result jsonb NOT NULL
);

CREATE TABLE investigation_issues (
    deployment_id uuid PRIMARY KEY REFERENCES investigations(deployment_id),
    status text NOT NULL CHECK (status IN ('SUBMITTING', 'NEEDS_REVIEW', 'CREATED')),
    number integer,
    url text,
    CHECK ((status = 'CREATED' AND number > 0 AND url IS NOT NULL) OR
           (status <> 'CREATED' AND number IS NULL AND url IS NULL))
);

CREATE FUNCTION prior_confirmed_incidents(target uuid)
RETURNS TABLE (deployment_id uuid, version text, deployed_at timestamptz, operation text, signal text)
LANGUAGE sql STABLE AS $$
    SELECT DISTINCT ON (prior.id) prior.id, prior.version::text, prior.deployed_at,
           candidate.value->>'operation', candidate.value->>'signal'
    FROM deployments current_release
    JOIN deployments prior ON prior.project_id = current_release.project_id
        AND prior.service_key = current_release.service_key
        AND prior.environment_key = current_release.environment_key
        AND prior.deployed_at < current_release.deployed_at
    JOIN investigations i ON i.deployment_id = prior.id
    JOIN investigation_evaluations e ON e.deployment_id = prior.id AND e.verdict = 'CONFIRMED'
    CROSS JOIN LATERAL (
        SELECT i.report #> ARRAY['rootCauseAnalysis', 'candidates', (e.candidate_rank - 1)::text]
    ) candidate(value)
    WHERE current_release.id = target AND candidate.value->>'operation' IS NOT NULL
    ORDER BY prior.id, e.candidate_rank
$$;
