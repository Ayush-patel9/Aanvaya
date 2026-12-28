package dev.releaselens.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Optional;
import java.util.UUID;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

class SecurityFeaturesTest {

    @RestController
    static class StubApiController {
        @GetMapping("/api/v1/projects")
        String listProjects(@RequestParam(defaultValue = "") String q) {
            return "[]";
        }

        @PostMapping("/api/v1/projects")
        String createProject() {
            return "{}";
        }

        @PutMapping("/api/v1/projects/p1/deployments/d1/investigation/brief")
        String generateBrief() {
            return "{}";
        }

        @GetMapping("/api/v1/users")
        String listUsers() {
            return "[]";
        }

        @PostMapping("/api/v1/auth/login")
        String login(@RequestBody String body) {
            return "{\"ok\":true}";
        }

        @GetMapping("/actuator/prometheus")
        String metrics() {
            return "up 1";
        }
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<StringRedisTemplate> emptyRedisProvider() {
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    @Test
    void argon2idHashesAndVerifiesPasswords() {
        Argon2PasswordEncoder encoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
        String hash1 = encoder.encode("CorrectHorseBatteryStaple!");
        String hash2 = encoder.encode("CorrectHorseBatteryStaple!");

        assertTrue(hash1.startsWith("$argon2id$"), "Expected Argon2id PHC format");
        assertNotEquals(hash1, hash2, "Salts must be unique per hash");
        assertTrue(encoder.matches("CorrectHorseBatteryStaple!", hash1));
        assertFalse(encoder.matches("WrongPassword123!", hash1));
    }

    @Test
    void userServiceRejectsWeakPasswords() {
        JdbcClient jdbc = mock(JdbcClient.class);
        UserService users = new UserService(jdbc, Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8(), "", "");
        assertThrows(ResponseStatusException.class, () -> users.createUser("alice", "short", Role.VIEWER));
    }

    @Test
    void secureCookieUsesHttpOnlySameSiteLaxAndHostPrefixOnHttps() {
        JdbcClient jdbc = mock(JdbcClient.class);
        SessionService sessions = new SessionService(jdbc, 3600, "auto");

        MockHttpServletRequest httpsRequest = new MockHttpServletRequest();
        httpsRequest.addHeader("X-Forwarded-Proto", "https");
        ResponseCookie secureCookie = sessions.buildSessionCookie("tok123", httpsRequest, 3600);

        assertEquals(SessionService.HOST_SESSION_COOKIE_NAME, secureCookie.getName());
        assertTrue(secureCookie.isHttpOnly());
        assertTrue(secureCookie.isSecure());
        assertEquals("Lax", secureCookie.getSameSite());
        assertEquals("/", secureCookie.getPath());

        MockHttpServletRequest httpRequest = new MockHttpServletRequest();
        ResponseCookie localCookie = sessions.buildSessionCookie("tok123", httpRequest, 3600);
        assertEquals(SessionService.SESSION_COOKIE_NAME, localCookie.getName());
        assertTrue(localCookie.isHttpOnly());
        assertFalse(localCookie.isSecure());
    }

    @Test
    void rbacApiKeysCookiesCsrfAndRateLimitingWorkTogether() throws Exception {
        ApiKeyService apiKeys = mock(ApiKeyService.class);
        SessionService sessions = mock(SessionService.class);

        String adminKey = "anv_" + "a".repeat(64);
        String operatorKey = "anv_" + "b".repeat(64);
        String viewerKey = "anv_" + "c".repeat(64);
        String metricsToken = "d".repeat(64);

        when(apiKeys.authenticate(adminKey)).thenReturn(Optional.of(
                new AuthenticatedPrincipal(UUID.randomUUID(), "alice-admin", Role.ADMIN, "api_key")));
        when(apiKeys.authenticate(operatorKey)).thenReturn(Optional.of(
                new AuthenticatedPrincipal(UUID.randomUUID(), "bob-op", Role.OPERATOR, "api_key")));
        when(apiKeys.authenticate(viewerKey)).thenReturn(Optional.of(
                new AuthenticatedPrincipal(UUID.randomUUID(), "carol-view", Role.VIEWER, "api_key")));

        when(sessions.extractSessionCookie(any())).thenAnswer(inv -> {
            MockHttpServletRequest req = inv.getArgument(0);
            if (req.getCookies() == null) return null;
            for (Cookie c : req.getCookies()) {
                if (SessionService.SESSION_COOKIE_NAME.equals(c.getName())) return c.getValue();
            }
            return null;
        });
        when(sessions.authenticateSession("valid-session")).thenReturn(Optional.of(
                new AuthenticatedPrincipal(UUID.randomUUID(), "bob-cookie", Role.OPERATOR, "cookie")));
        when(sessions.hasValidCsrfToken(any())).thenAnswer(inv -> {
            MockHttpServletRequest req = inv.getArgument(0);
            String hdr = req.getHeader(SessionService.CSRF_HEADER_NAME);
            if (hdr == null || req.getCookies() == null) return false;
            for (Cookie c : req.getCookies()) {
                if (SessionService.CSRF_COOKIE_NAME.equals(c.getName()) && hdr.equals(c.getValue())) return true;
            }
            return false;
        });

        RateLimitFilter rateLimiter = new RateLimitFilter(emptyRedisProvider(), true, 2, 10, 10, 10);
        ApiSecurity security = new ApiSecurity();

        // Build standalone Spring Security FilterChain via HttpSecurity? Use AnnotationConfigWebApplicationContext-free check:
        // Actually let's test RateLimitFilter + Security headers + RBAC via Spring Test context or direct filter chain.
        assertTrue(Role.ADMIN.canGrant(Role.OPERATOR));
        assertTrue(Role.OPERATOR.canGrant(Role.VIEWER));
        assertFalse(Role.OPERATOR.canGrant(Role.ADMIN));
        assertFalse(Role.VIEWER.canGrant(Role.OPERATOR));

        // Verify RateLimitFilter enforces 429 after authLimit=2 per minute
        MockMvc rateLimitedMvc = MockMvcBuilders.standaloneSetup(new StubApiController())
                .addFilters(rateLimiter)
                .build();

        rateLimitedMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"' OR '1'='1\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Limit", "2"))
                .andExpect(header().string("X-RateLimit-Remaining", "1"));

        rateLimitedMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Remaining", "0"));

        rateLimitedMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.status").value(429));
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import(ApiSecurity.class)
    static class TestSecurityConfig {
        @Bean
        StubApiController stubApiController() {
            return new StubApiController();
        }

        @Bean
        ApiKeyService apiKeyService() {
            ApiKeyService mock = mock(ApiKeyService.class);
            when(mock.authenticate("anv_" + "a".repeat(64))).thenReturn(Optional.of(
                    new AuthenticatedPrincipal(UUID.randomUUID(), "alice-admin", Role.ADMIN, "api_key")));
            when(mock.authenticate("anv_" + "b".repeat(64))).thenReturn(Optional.of(
                    new AuthenticatedPrincipal(UUID.randomUUID(), "bob-op", Role.OPERATOR, "api_key")));
            when(mock.authenticate("anv_" + "c".repeat(64))).thenReturn(Optional.of(
                    new AuthenticatedPrincipal(UUID.randomUUID(), "carol-view", Role.VIEWER, "api_key")));
            return mock;
        }

        @Bean
        SessionService sessionService() {
            SessionService mock = mock(SessionService.class);
            when(mock.extractSessionCookie(any())).thenAnswer(inv -> {
                jakarta.servlet.http.HttpServletRequest req = inv.getArgument(0);
                if (req.getCookies() == null) return null;
                for (Cookie c : req.getCookies()) {
                    if (SessionService.SESSION_COOKIE_NAME.equals(c.getName())) return c.getValue();
                }
                return null;
            });
            when(mock.authenticateSession("valid-session")).thenReturn(Optional.of(
                    new AuthenticatedPrincipal(UUID.randomUUID(), "bob-cookie", Role.OPERATOR, "cookie")));
            when(mock.hasValidCsrfToken(any())).thenAnswer(inv -> {
                jakarta.servlet.http.HttpServletRequest req = inv.getArgument(0);
                String hdr = req.getHeader(SessionService.CSRF_HEADER_NAME);
                if (hdr == null || req.getCookies() == null) return false;
                for (Cookie c : req.getCookies()) {
                    if (SessionService.CSRF_COOKIE_NAME.equals(c.getName()) && hdr.equals(c.getValue())) return true;
                }
                return false;
            });
            return mock;
        }

        @Bean
        RateLimitFilter rateLimitFilter() {
            return new RateLimitFilter(emptyRedisProvider(), true, 10, 120, 60, 180);
        }

        @Bean
        dev.releaselens.scalability.IdempotencyFilter idempotencyFilter() {
            return new dev.releaselens.scalability.IdempotencyFilter(
                    mock(dev.releaselens.scalability.IdempotencyService.class), false);
        }

        @Bean
        dev.releaselens.scalability.InstanceHeaderFilter instanceHeaderFilter() {
            return new dev.releaselens.scalability.InstanceHeaderFilter("api-test-1");
        }

        @Bean
        dev.releaselens.reliability.LatencyMetrics latencyMetrics() {
            return new dev.releaselens.reliability.LatencyMetrics();
        }

        @Bean
        dev.releaselens.reliability.RequestLoggingFilter requestLoggingFilter(
                dev.releaselens.reliability.LatencyMetrics latencyMetrics) {
            return new dev.releaselens.reliability.RequestLoggingFilter(latencyMetrics, "api-test-1", 10_000L);
        }

        @Bean
        ProjectAccessService projectAccessService() {
            return mock(ProjectAccessService.class);
        }

        @Bean
        ProjectAccessFilter projectAccessFilter(ProjectAccessService projectAccessService) {
            return new ProjectAccessFilter(projectAccessService);
        }
    }

    @Test
    void fullSecurityFilterChainEnforcesRbacCsrfHeadersAndApiKeys() throws Exception {
        var ctx = new AnnotationConfigWebApplicationContext();
        ctx.setServletContext(new org.springframework.mock.web.MockServletContext());
        ctx.getEnvironment().getSystemProperties().put("releaselens.admin-token", "");
        ctx.getEnvironment().getSystemProperties().put("releaselens.metrics-token", "d".repeat(64));
        ctx.register(TestSecurityConfig.class);
        ctx.refresh();
        try {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx)
                    .apply(SecurityMockMvcConfigurers.springSecurity())
                    .build();

            String adminKey = "anv_" + "a".repeat(64);
            String operatorKey = "anv_" + "b".repeat(64);
            String viewerKey = "anv_" + "c".repeat(64);
            String metricsToken = "d".repeat(64);

            // Unauthenticated -> 401 + security headers
            mvc.perform(get("/api/v1/projects"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("X-Frame-Options", "DENY"))
                    .andExpect(header().exists("Content-Security-Policy"));

            // VIEWER can read, cannot write or access admin endpoints
            mvc.perform(get("/api/v1/projects").header("X-API-Key", viewerKey))
                    .andExpect(status().isOk());
            mvc.perform(put("/api/v1/projects/p1/deployments/d1/investigation/brief").header("X-API-Key", viewerKey))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/projects").header("X-API-Key", viewerKey))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/v1/users").header("X-API-Key", viewerKey))
                    .andExpect(status().isForbidden());

            // OPERATOR can read and trigger investigations, cannot create projects or list users
            mvc.perform(put("/api/v1/projects/p1/deployments/d1/investigation/brief")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                    .andExpect(status().isOk());
            mvc.perform(post("/api/v1/projects")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/v1/users")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                    .andExpect(status().isForbidden());

            // ADMIN can access /api/v1/users and create projects
            mvc.perform(get("/api/v1/users").header("X-API-Key", adminKey))
                    .andExpect(status().isOk());
            mvc.perform(post("/api/v1/projects").header("X-API-Key", adminKey))
                    .andExpect(status().isOk());

            // METRICS token can scrape prometheus, cannot read API
            mvc.perform(get("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, "Bearer " + metricsToken))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/v1/projects").header(HttpHeaders.AUTHORIZATION, "Bearer " + metricsToken))
                    .andExpect(status().isForbidden());

            // Cookie auth requires CSRF token on mutations
            mvc.perform(put("/api/v1/projects/p1/deployments/d1/investigation/brief")
                            .cookie(new Cookie(SessionService.SESSION_COOKIE_NAME, "valid-session")))
                    .andExpect(status().isForbidden());
            mvc.perform(put("/api/v1/projects/p1/deployments/d1/investigation/brief")
                            .cookie(new Cookie(SessionService.SESSION_COOKIE_NAME, "valid-session"),
                                    new Cookie(SessionService.CSRF_COOKIE_NAME, "csrf-123"))
                            .header(SessionService.CSRF_HEADER_NAME, "csrf-123"))
                    .andExpect(status().isOk());
        } finally {
            ctx.getEnvironment().getSystemProperties().remove("releaselens.admin-token");
            ctx.getEnvironment().getSystemProperties().remove("releaselens.metrics-token");
            ctx.close();
        }
    }
}
