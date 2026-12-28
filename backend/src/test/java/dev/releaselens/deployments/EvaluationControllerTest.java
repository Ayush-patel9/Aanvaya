package dev.releaselens.deployments;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

class EvaluationControllerTest {
    @Test
    void validatesBoundaryDatesAndAllowsOpenOrEqualRanges() {
        OffsetDateTime t1 = OffsetDateTime.of(2026, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime t2 = OffsetDateTime.of(2026, 12, 7, 23, 59, 59, 0, ZoneOffset.UTC);

        assertDoesNotThrow(() -> EvaluationController.validateRange(null, null));
        assertDoesNotThrow(() -> EvaluationController.validateRange(t1, null));
        assertDoesNotThrow(() -> EvaluationController.validateRange(null, t2));
        assertDoesNotThrow(() -> EvaluationController.validateRange(t1, t1));
        assertDoesNotThrow(() -> EvaluationController.validateRange(t1, t2));
        assertThrows(ResponseStatusException.class, () -> EvaluationController.validateRange(t2, t1));
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsEmptySummaryWhenNoCandidatesMatchSelectedWindow() {
        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<EvaluationController.Summary> mapped = mock(JdbcClient.MappedQuerySpec.class);

        var empty = new EvaluationController.Summary(0, 0, 0, 0, 0, 0, 0, 0, null, null);
        when(jdbc.sql(anyString())).thenReturn(spec);
        when(spec.param(eq("project"), any())).thenReturn(spec);
        when(spec.param(eq("from"), any(), eq(Types.TIMESTAMP_WITH_TIMEZONE))).thenReturn(spec);
        when(spec.param(eq("to"), any(), eq(Types.TIMESTAMP_WITH_TIMEZONE))).thenReturn(spec);
        when(spec.query(EvaluationController.Summary.class)).thenReturn(mapped);
        when(mapped.single()).thenReturn(empty);

        var controller = new EvaluationController(jdbc);
        OffsetDateTime start = OffsetDateTime.of(2026, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime end = OffsetDateTime.of(2026, 12, 2, 0, 0, 0, 0, ZoneOffset.UTC);
        var result = controller.summary(UUID.randomUUID(), start, end);

        assertDoesNotThrow(() -> result.candidates());
        org.junit.jupiter.api.Assertions.assertEquals(0L, result.candidates());
        org.junit.jupiter.api.Assertions.assertNull(result.reviewCoverage());
    }
}
