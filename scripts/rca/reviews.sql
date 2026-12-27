COPY (
    SELECT d.id AS deployment_id, e.verdict, candidate.value->>'baselineTraceCount' AS baseline,
           candidate.value->>'releaseTraceCount' AS release, candidate.value->>'signal' AS signal
    FROM investigation_evaluations e
    JOIN deployments d ON d.id = e.deployment_id
    JOIN investigations i ON i.deployment_id = d.id
    CROSS JOIN LATERAL (
        SELECT i.report #> ARRAY['rootCauseAnalysis', 'candidates', (e.candidate_rank - 1)::text]
    ) candidate(value)
    WHERE e.verdict IN ('CONFIRMED', 'REJECTED')
      AND jsonb_typeof(candidate.value->'baselineTraceCount') = 'number'
      AND jsonb_typeof(candidate.value->'releaseTraceCount') = 'number'
      AND candidate.value->>'signal' IN ('ERROR_SPAN', 'SLOW_SPAN')
    ORDER BY d.deployed_at, d.id, e.candidate_rank
) TO STDOUT WITH CSV HEADER;
