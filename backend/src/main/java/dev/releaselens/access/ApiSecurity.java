package dev.releaselens.access;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import dev.releaselens.reliability.RequestLoggingFilter;
import dev.releaselens.scalability.IdempotencyFilter;
import dev.releaselens.scalability.InstanceHeaderFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity
class ApiSecurity {
    private static final Set<String> SAFE_HTTP_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
    private static final String BEARER_PREFIX = "Bearer ";

    @Bean
    Argon2PasswordEncoder passwordEncoder() {
        return Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    SecurityFilterChain apiSecurityFilterChain(
            HttpSecurity http,
            @Value("${releaselens.admin-token:}") String adminToken,
            @Value("${releaselens.metrics-token:}") String metricsToken,
            ApiKeyService apiKeys,
            SessionService sessions,
            RateLimitFilter rateLimitFilter,
            IdempotencyFilter idempotencyFilter,
            InstanceHeaderFilter instanceHeaderFilter,
            RequestLoggingFilter requestLoggingFilter,
            ProjectAccessFilter projectAccessFilter) throws Exception {
        byte[] adminDigest = adminToken.isBlank() ? null : BearerTokens.digest(adminToken);
        byte[] metricsDigest = metricsToken.isBlank() ? null : BearerTokens.digest(metricsToken);
        if (!adminToken.isBlank() && adminToken.equals(metricsToken)) {
            throw new IllegalArgumentException("Administrator and metrics credentials must be distinct");
        }

        var authenticationFilter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                    FilterChain chain) throws ServletException, IOException {
                String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
                String apiKeyHeader = request.getHeader("X-API-Key");

                if (adminDigest != null && BearerTokens.matches(authorization, adminDigest)) {
                    authenticate(new AuthenticatedPrincipal(null, "administrator", Role.ADMIN, "admin_token"),
                            Role.ADMIN.authority());
                } else if (metricsDigest != null && BearerTokens.matches(authorization, metricsDigest)) {
                    authenticate(new AuthenticatedPrincipal(null, "prometheus", Role.ADMIN, "metrics_token"),
                            "ROLE_METRICS");
                } else {
                    String candidateKey = extractApiKey(authorization, apiKeyHeader);
                    if (candidateKey != null) {
                        Optional<AuthenticatedPrincipal> keyPrincipal = apiKeys.authenticate(candidateKey);
                        if (keyPrincipal.isPresent()) {
                            AuthenticatedPrincipal p = keyPrincipal.get();
                            authenticate(p, p.role().authority());
                        }
                    } else {
                        String rawSession = sessions.extractSessionCookie(request);
                        if (rawSession != null) {
                            Optional<AuthenticatedPrincipal> sessionPrincipal = sessions.authenticateSession(rawSession);
                            if (sessionPrincipal.isPresent()) {
                                if (!SAFE_HTTP_METHODS.contains(request.getMethod())
                                        && !sessions.hasValidCsrfToken(request)) {
                                    response.setStatus(HttpStatus.FORBIDDEN.value());
                                    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                                    response.getWriter().write("""
                                            {"type":"about:blank","title":"Forbidden","status":403,"detail":"Invalid or missing CSRF token."}""");
                                    return;
                                }
                                AuthenticatedPrincipal p = sessionPrincipal.get();
                                authenticate(p, p.role().authority());
                            }
                        }
                    }
                }
                chain.doFilter(request, response);
            }
        };

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .contentTypeOptions(opt -> {})
                        .frameOptions(frame -> frame.deny())
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'"))
                        .permissionsPolicyHeader(perm -> perm.policy("geolocation=(), microphone=(), camera=()")))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, exception) -> {
                    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                }))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET,
                                "/", "/console", "/console/**",
                                "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/bootstrap-status").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/bootstrap", "/api/v1/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/ingest/projects/{projectId}/deployments",
                                "/api/v1/ingest/projects/{projectId}/github").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus").hasRole("METRICS")
                        .requestMatchers("/api/v1/auth/me", "/api/v1/auth/logout", "/api/v1/auth/password").authenticated()
                        .requestMatchers("/api/v1/users/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/api-keys", "/api/v1/api-keys/**").hasAnyRole("ADMIN", "OPERATOR", "VIEWER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/projects").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/projects/{projectId}/ingestion-token",
                                "/api/v1/projects/{projectId}/services",
                                "/api/v1/projects/{projectId}/environments").hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(HttpMethod.GET, "/api/v1/**").hasAnyRole("ADMIN", "OPERATOR", "VIEWER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/**").hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/**").hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(HttpMethod.PATCH, "/api/v1/**").hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/**").hasAnyRole("ADMIN", "OPERATOR")
                        .anyRequest().denyAll())
                .addFilterBefore(requestLoggingFilter, AnonymousAuthenticationFilter.class)
                .addFilterBefore(instanceHeaderFilter, AnonymousAuthenticationFilter.class)
                .addFilterBefore(authenticationFilter, AnonymousAuthenticationFilter.class)
                .addFilterAfter(projectAccessFilter, authenticationFilter.getClass())
                .addFilterAfter(rateLimitFilter, ProjectAccessFilter.class)
                .addFilterAfter(idempotencyFilter, RateLimitFilter.class)
                .build();
    }

    private static String extractApiKey(String authorization, String apiKeyHeader) {
        if (apiKeyHeader != null && apiKeyHeader.startsWith(ApiKeyService.KEY_PREFIX)) {
            return apiKeyHeader;
        }
        if (authorization != null
                && authorization.length() > BEARER_PREFIX.length()
                && authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            String token = authorization.substring(BEARER_PREFIX.length());
            if (token.startsWith(ApiKeyService.KEY_PREFIX)) {
                return token;
            }
        }
        return null;
    }

    private static void authenticate(AuthenticatedPrincipal principal, String role) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(
                principal, null, List.of(new SimpleGrantedAuthority(role)));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
}
