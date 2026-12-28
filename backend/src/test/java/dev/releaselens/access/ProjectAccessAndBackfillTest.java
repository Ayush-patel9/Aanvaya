package dev.releaselens.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

class ProjectAccessAndBackfillTest {

    @RestController
    static class StubProjectController {
        @GetMapping("/api/v1/projects/{projectId}/deployments")
        String deployments(@PathVariable UUID projectId) {
            return "[]";
        }

        @PostMapping("/api/v1/projects/{projectId}/outbox/backfill")
        String backfill(@PathVariable UUID projectId) {
            return "{}";
        }

        @PutMapping("/api/v1/projects/{projectId}/regression-rules")
        String rules(@PathVariable UUID projectId) {
            return "{}";
        }

        @PostMapping("/api/v1/projects/{projectId}/github-webhook")
        String webhook(@PathVariable UUID projectId) {
            return "{}";
        }

        @GetMapping("/api/v1/knowledge/search")
        String search(@RequestParam UUID projectId) {
            return "[]";
        }
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private static void setPrincipal(AuthenticatedPrincipal principal) {
        var auth = UsernamePasswordAuthenticationToken.authenticated(
                principal, null, List.of(new SimpleGrantedAuthority(principal.role().authority())));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    @Test
    void projectRoleHierarchyAndRequiredRoleMappingAreStrict() {
        assertTrue(ProjectRole.PROJECT_ADMIN.satisfies(ProjectRole.PROJECT_OPERATOR));
        assertTrue(ProjectRole.PROJECT_ADMIN.satisfies(ProjectRole.PROJECT_VIEWER));
        assertTrue(ProjectRole.PROJECT_OPERATOR.satisfies(ProjectRole.PROJECT_VIEWER));
        assertFalse(ProjectRole.PROJECT_OPERATOR.satisfies(ProjectRole.PROJECT_ADMIN));
        assertFalse(ProjectRole.PROJECT_VIEWER.satisfies(ProjectRole.PROJECT_OPERATOR));

        UUID id = UUID.randomUUID();
        assertEquals(ProjectRole.PROJECT_VIEWER,
                ProjectAccessFilter.requiredRole("GET", "/api/v1/projects/" + id + "/deployments"));
        assertEquals(ProjectRole.PROJECT_OPERATOR,
                ProjectAccessFilter.requiredRole("POST", "/api/v1/projects/" + id + "/outbox/backfill"));
        assertEquals(ProjectRole.PROJECT_ADMIN,
                ProjectAccessFilter.requiredRole("PUT", "/api/v1/projects/" + id + "/regression-rules"));
        assertEquals(ProjectRole.PROJECT_ADMIN,
                ProjectAccessFilter.requiredRole("POST", "/api/v1/projects/" + id + "/github-webhook"));
        assertEquals(ProjectRole.PROJECT_ADMIN,
                ProjectAccessFilter.requiredRole("POST", "/api/v1/projects/" + id + "/ingestion-token"));
        assertEquals(ProjectRole.PROJECT_ADMIN,
                ProjectAccessFilter.requiredRole("PUT", "/api/v1/projects/" + id + "/members/" + UUID.randomUUID()));
    }

    @Test
    void operatorCannotReadOrModifyAnotherProjectsRecordsOrIntegrations() throws Exception {
        UUID projectA = UUID.randomUUID();
        UUID projectB = UUID.randomUUID();
        var operatorA = new AuthenticatedPrincipal(UUID.randomUUID(), "alice-op", Role.OPERATOR, "cookie");
        var admin = new AuthenticatedPrincipal(UUID.randomUUID(), "root-admin", Role.ADMIN, "cookie");

        ProjectAccessService access = mock(ProjectAccessService.class);
        when(access.hasAccess(operatorA, projectA, ProjectRole.PROJECT_VIEWER)).thenReturn(true);
        when(access.hasAccess(operatorA, projectA, ProjectRole.PROJECT_OPERATOR)).thenReturn(true);
        when(access.hasAccess(operatorA, projectA, ProjectRole.PROJECT_ADMIN)).thenReturn(false);
        when(access.hasAccess(operatorA, projectB, ProjectRole.PROJECT_VIEWER)).thenReturn(false);
        when(access.hasAccess(operatorA, projectB, ProjectRole.PROJECT_OPERATOR)).thenReturn(false);
        when(access.hasAccess(operatorA, projectB, ProjectRole.PROJECT_ADMIN)).thenReturn(false);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new StubProjectController())
                .addFilters(new ProjectAccessFilter(access))
                .build();

        // Operator assigned to Project A can read deployments, search knowledge, and run backfill on Project A.
        setPrincipal(operatorA);
        mvc.perform(get("/api/v1/projects/" + projectA + "/deployments"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/knowledge/search").param("projectId", projectA.toString()))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/projects/" + projectA + "/outbox/backfill")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());

        // Operator cannot configure PROJECT_ADMIN integrations even on Project A.
        mvc.perform(put("/api/v1/projects/" + projectA + "/regression-rules"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        mvc.perform(post("/api/v1/projects/" + projectA + "/github-webhook"))
                .andExpect(status().isForbidden());

        // Operator from Project A is strictly blocked from Project B reads, backfill, knowledge, and integrations.
        mvc.perform(get("/api/v1/projects/" + projectB + "/deployments"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/knowledge/search").param("projectId", projectB.toString()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/projects/" + projectB + "/outbox/backfill"))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/v1/projects/" + projectB + "/regression-rules"))
                .andExpect(status().isForbidden());

        // Global ADMIN can access both projects and integration settings.
        setPrincipal(admin);
        mvc.perform(get("/api/v1/projects/" + projectB + "/deployments"))
                .andExpect(status().isOk());
        mvc.perform(put("/api/v1/projects/" + projectB + "/regression-rules"))
                .andExpect(status().isOk());
    }
}
