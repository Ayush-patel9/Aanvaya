package dev.releaselens.deployments;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/projects/{projectId}")
class EvaluationController {
    private static final String REVIEWS = "/deployments/{deploymentId}/investigation/evaluation";
    private final JdbcClient jdbc;

    EvaluationController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    enum Verdict { CONFIRMED, REJECTED, UNSURE }
    record ReviewRequest(Verdict verdict, String note) {}
    record Review(int candidateRank, String verdict, String note, OffsetDateTime updatedAt) {}
    record Summary(long investigationsWithCandidates, long candidates, long reviewed, long confirmed,
            long rejected, long unsure, long topCandidateDecisions, long topCandidateConfirmed,
            Double reviewCoverage, Double topCandidateConfirmationRate) {}

    @PutMapping(REVIEWS + "/{rank}")
    Review review(@PathVariable UUID projectId, @PathVariable UUID deploymentId, @PathVariable int rank,
            @RequestBody ReviewRequest request) {
        String note = request.note() == null ? "" : request.note().strip();
        if (rank < 1 || request.verdict() == null || note.length() > 2000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide a positive rank, a verdict and a note of at most 2000 characters");
        }
        return jdbc.sql("""
                INSERT INTO investigation_evaluations (deployment_id, candidate_rank, verdict, note)
                SELECT i.deployment_id, :rank, :verdict, :note
                FROM investigations i JOIN deployments d ON d.id = i.deployment_id
                WHERE d.project_id = :project AND d.id = :deployment
                  AND jsonb_array_length(i.report #> '{rootCauseAnalysis,candidates}') >= :rank
                ON CONFLICT (deployment_id, candidate_rank) DO UPDATE
                    SET verdict = EXCLUDED.verdict, note = EXCLUDED.note, updated_at = now()
                RETURNING candidate_rank, verdict, note, updated_at
                """).param("project", projectId).param("deployment", deploymentId)
                .param("rank", rank).param("verdict", request.verdict().name()).param("note", note)
                .query(Review.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "RCA candidate not found"));
    }

    @GetMapping(REVIEWS)
    List<Review> reviews(@PathVariable UUID projectId, @PathVariable UUID deploymentId) {
        boolean exists = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM investigations i JOIN deployments d ON d.id = i.deployment_id
                               WHERE d.project_id = :project AND d.id = :deployment)
                """).param("project", projectId).param("deployment", deploymentId).query(Boolean.class).single();
        if (!exists) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Investigation not found");
        }
        return jdbc.sql("""
                SELECT candidate_rank, verdict, note, updated_at
                FROM investigation_evaluations WHERE deployment_id = :deployment ORDER BY candidate_rank
                """).param("deployment", deploymentId).query(Review.class).list();
    }

    @GetMapping("/evaluation")
    Summary summary(
            @PathVariable UUID projectId,
            @RequestParam(required = false) OffsetDateTime from,
            @RequestParam(required = false) OffsetDateTime to) {
        validateRange(from, to);
        return jdbc.sql("""
                WITH candidates AS (
                    SELECT i.deployment_id, c.rank
                    FROM investigations i JOIN deployments d ON d.id = i.deployment_id
                    CROSS JOIN LATERAL jsonb_array_elements(i.report #> '{rootCauseAnalysis,candidates}')
                        WITH ORDINALITY AS c(candidate, rank)
                    WHERE d.project_id = :project
                      AND d.deployed_at >= COALESCE(:from, '-infinity'::timestamptz)
                      AND d.deployed_at <= COALESCE(:to, 'infinity'::timestamptz)
                )
                SELECT count(DISTINCT c.deployment_id) AS investigations_with_candidates,
                       count(*) AS candidates, count(e.verdict) AS reviewed,
                       count(*) FILTER (WHERE e.verdict = 'CONFIRMED') AS confirmed,
                       count(*) FILTER (WHERE e.verdict = 'REJECTED') AS rejected,
                       count(*) FILTER (WHERE e.verdict = 'UNSURE') AS unsure,
                       count(*) FILTER (WHERE c.rank = 1 AND e.verdict IN ('CONFIRMED', 'REJECTED'))
                           AS top_candidate_decisions,
                       count(*) FILTER (WHERE c.rank = 1 AND e.verdict = 'CONFIRMED') AS top_candidate_confirmed,
                       count(e.verdict)::double precision / NULLIF(count(*), 0) AS review_coverage,
                       (count(*) FILTER (WHERE c.rank = 1 AND e.verdict = 'CONFIRMED'))::double precision
                           / NULLIF(count(*) FILTER (WHERE c.rank = 1 AND e.verdict IN ('CONFIRMED', 'REJECTED')), 0)
                           AS top_candidate_confirmation_rate
                FROM candidates c LEFT JOIN investigation_evaluations e
                  ON e.deployment_id = c.deployment_id AND e.candidate_rank = c.rank
                """)
                .param("project", projectId)
                .param("from", from, Types.TIMESTAMP_WITH_TIMEZONE)
                .param("to", to, Types.TIMESTAMP_WITH_TIMEZONE)
                .query(Summary.class).single();
    }

    static void validateRange(OffsetDateTime from, OffsetDateTime to) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "'from' must not be after 'to'");
        }
    }
}
