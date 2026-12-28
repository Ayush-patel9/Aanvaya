package dev.releaselens.deployments;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import dev.releaselens.catalog.ProjectCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

class OutboxBackfillControllerTest {
    @Test
    void rejectsInvertedDateRangesOnPreviewAndBackfill() {
        var controller = new OutboxBackfillController(mock(JdbcClient.class), mock(ProjectCatalog.class));
        UUID projectId = UUID.randomUUID();
        OffsetDateTime earlier = OffsetDateTime.of(2026, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime later = OffsetDateTime.of(2026, 12, 2, 0, 0, 0, 0, ZoneOffset.UTC);

        assertThrows(ResponseStatusException.class, () -> controller.preview(projectId, later, earlier, 50));
        assertThrows(ResponseStatusException.class, () -> controller.backfill(
                projectId, new OutboxBackfillController.BackfillRequest(later, earlier, List.of())));
    }
}
