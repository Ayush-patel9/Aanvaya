package dev.releaselens.access;

import java.io.IOException;
import java.util.List;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
class ApiSecurity {
    @Bean
    SecurityFilterChain apiSecurityFilterChain(HttpSecurity http,
            @Value("${releaselens.admin-token}") String adminToken,
            @Value("${releaselens.metrics-token}") String metricsToken) throws Exception {
        byte[] adminDigest = BearerTokens.digest(adminToken);
        byte[] metricsDigest = metricsToken.isBlank() ? null : BearerTokens.digest(metricsToken);
        if (adminToken.equals(metricsToken)) {
            throw new IllegalArgumentException("Administrator and metrics credentials must be distinct");
        }
        var bearerAuthentication = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                    FilterChain chain) throws ServletException, IOException {
                String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
                if (BearerTokens.matches(authorization, adminDigest)) {
                    authenticate("administrator", "ROLE_ADMIN");
                } else if (metricsDigest != null && BearerTokens.matches(authorization, metricsDigest)) {
                    authenticate("prometheus", "ROLE_METRICS");
                }
                chain.doFilter(request, response);
            }
        };

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, exception) -> {
                    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                }))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET,
                                "/", "/console", "/console/**",
                                "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus").hasRole("METRICS")
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/ingest/projects/{projectId}/deployments",
                                "/api/v1/ingest/projects/{projectId}/github").permitAll()
                        .requestMatchers("/api/v1/**").hasRole("ADMIN")
                        .anyRequest().denyAll())
                .addFilterBefore(bearerAuthentication, AnonymousAuthenticationFilter.class)
                .build();
    }

    private static void authenticate(String principal, String role) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(
                principal, null, List.of(new SimpleGrantedAuthority(role)));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
}
