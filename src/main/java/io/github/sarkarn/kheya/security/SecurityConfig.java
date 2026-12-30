package io.github.sarkarn.kheya.security;

import io.github.sarkarn.kheya.audit.AuditLog;
import io.github.sarkarn.kheya.config.KheyaProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.DispatcherType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.ExceptionTranslationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * API keys: every endpoint except /actuator/health needs an X-API-Key header holding a configured
 * key, and the key's role must allow the request: READ for GET requests, OPERATE for other
 * requests, ADMIN for reloading definitions and reading the audit log. Keys come from
 * {@code kheya.security.api-keys} (env KHEYA_API_KEYS, comma separated, role ADMIN) and
 * {@code kheya.security.keys} (named, with a role). Without keys the API is open, but only in
 * the local environment; anywhere else the application does not start. Changes are audited.
 */
@Slf4j
@Configuration
public class SecurityConfig {

    static final String LOCAL = "local";

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, KheyaProperties properties, AuditLog audit,
                                    MeterRegistry meters) throws Exception {
        List<ApiKeyFilter.Key> keys = keys(properties.security());
        boolean open = keys.isEmpty();
        if (open) {
            if (!LOCAL.equals(properties.environment())) {
                throw new IllegalStateException("No API keys are set (kheya.security.api-keys, KHEYA_API_KEYS or"
                        + " kheya.security.keys); they are required in environment '" + properties.environment() + "'");
            }
            log.warn("No API keys are set: the API is open to anyone who can reach it (allowed in the local"
                    + " environment only)");
        }
        Counter unauthorized = Counter.builder("kheya.api.unauthorized")
                .description("API requests refused for want of a valid key").register(meters);
        http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> {
                    requests.requestMatchers("/actuator/health", "/actuator/health/**").permitAll();
                    // Error dispatches (a 404, an uncaught error) only render the original request's error, and
                    // async dispatches (GET /api/v1/runs/{id}?waitFor=...) only write the answer to a request
                    // that was authorized when it came in.
                    requests.dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll();
                    if (open) {
                        requests.anyRequest().permitAll();
                    } else {
                        requests.requestMatchers(HttpMethod.GET, "/api/v1/audit", "/api/v1/audit/**").hasRole(ApiRole.ADMIN.name());
                        requests.requestMatchers(HttpMethod.POST, "/api/v1/definitions/reload").hasRole(ApiRole.ADMIN.name());
                        requests.requestMatchers(HttpMethod.GET).hasRole(ApiRole.READ.name());
                        requests.requestMatchers(HttpMethod.HEAD).hasRole(ApiRole.READ.name());
                        requests.anyRequest().hasRole(ApiRole.OPERATE.name());
                    }
                })
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized(unauthorized))
                        .accessDeniedHandler(forbidden()))
                .addFilterBefore(new ApiKeyFilter(keys), AnonymousAuthenticationFilter.class)
                .addFilterBefore(new AuditFilter(audit), ExceptionTranslationFilter.class);
        return http.build();
    }

    /** No users: stops Spring Boot from making a user with a generated password. */
    @Bean
    UserDetailsService noUsers() {
        return new InMemoryUserDetailsManager();
    }

    private static List<ApiKeyFilter.Key> keys(KheyaProperties.Security security) {
        List<ApiKeyFilter.Key> keys = new ArrayList<>();
        for (int i = 0; i < security.apiKeys().size(); i++) {
            keys.add(ApiKeyFilter.Key.of("key-" + (i + 1), ApiRole.ADMIN, security.apiKeys().get(i)));
        }
        for (KheyaProperties.Security.NamedKey key : security.keys()) {
            keys.add(ApiKeyFilter.Key.of(key.name(), ApiRole.valueOf(key.role()), key.key()));
        }
        return keys;
    }

    /** 401 as an RFC 9457 problem, like the API's other errors. */
    private static AuthenticationEntryPoint unauthorized(Counter counter) {
        return (request, response, ex) -> {
            counter.increment();
            problem(response, HttpStatus.UNAUTHORIZED, "A valid X-API-Key header is required");
        };
    }

    /** 403: the key is valid, but its role does not allow the request. */
    private static AccessDeniedHandler forbidden() {
        return (request, response, ex) -> problem(response, HttpStatus.FORBIDDEN,
                "The key '" + Actors.current().orElse("?") + "' may not " + request.getMethod() + " "
                        + request.getRequestURI() + ": its role does not allow it");
    }

    private static void problem(jakarta.servlet.http.HttpServletResponse response, HttpStatus status, String detail)
            throws java.io.IOException {
        response.setStatus(status.value());
        response.setContentType("application/problem+json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("type", "about:blank");
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("detail", detail);
        response.getWriter().write(io.github.sarkarn.kheya.definition.ConfigMapper.mapper().writeValueAsString(body));
    }
}
