package com.nns.job.system.security;

import com.nns.job.system.config.JobSystemProperties;
import jakarta.servlet.DispatcherType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * API keys: every endpoint except /actuator/health needs an X-API-Key header holding one of
 * {@code job-system.security.api-keys} (env JOB_API_KEYS, comma separated). Without keys the API
 * is open, but only in the local environment; anywhere else the application does not start.
 */
@Slf4j
@Configuration
public class SecurityConfig {

    static final String LOCAL = "local";

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, JobSystemProperties properties) throws Exception {
        List<String> keys = keys(properties);
        boolean open = keys.isEmpty();
        if (open) {
            if (!LOCAL.equals(properties.environment())) {
                throw new IllegalStateException("No API keys are set (job-system.security.api-keys or JOB_API_KEYS);"
                        + " they are required in environment '" + properties.environment() + "'");
            }
            log.warn("No API keys are set: the API is open to anyone who can reach it (allowed in the local"
                    + " environment only)");
        }
        http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> {
                    requests.requestMatchers("/actuator/health", "/actuator/health/**").permitAll();
                    // Error dispatches (a 404, an uncaught error) only render the original request's error.
                    requests.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
                    if (open) {
                        requests.anyRequest().permitAll();
                    } else {
                        requests.anyRequest().authenticated();
                    }
                })
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized()))
                .addFilterBefore(new ApiKeyFilter(keys), AnonymousAuthenticationFilter.class);
        return http.build();
    }

    /** No users: stops Spring Boot from making a user with a generated password. */
    @Bean
    UserDetailsService noUsers() {
        return new InMemoryUserDetailsManager();
    }

    private static List<String> keys(JobSystemProperties properties) {
        return properties.security().apiKeys().stream()
                .map(String::trim)
                .filter(key -> !key.isEmpty())
                .toList();
    }

    /** 401 as an RFC 9457 problem, like the API's other errors. */
    private static AuthenticationEntryPoint unauthorized() {
        return (request, response, ex) -> {
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            response.setContentType("application/problem+json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Unauthorized\",\"status\":401,"
                    + "\"detail\":\"A valid X-API-Key header is required\"}");
        };
    }
}
