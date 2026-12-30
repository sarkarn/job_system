package io.github.sarkarn.kheya.security;

import io.github.sarkarn.kheya.audit.AuditLog;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Records every request that changes something (not GET, HEAD or OPTIONS) to the API made with a
 * valid key, or to an open API, in JOB_AUDIT: also those refused, with 403 or any other error.
 * Requests without a valid key (401) have no actor and are only counted. Sits after the key is
 * checked and around authorization, so it sees the final answer.
 */
@Slf4j
public class AuditFilter extends OncePerRequestFilter {

    /** Request attribute a controller may set to say what the request changed. */
    public static final String DETAILS = AuditFilter.class.getName() + ".details";

    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Pattern JOB = Pattern.compile("^/api/v1/jobs/([^/]+)");
    private static final Pattern RUN = Pattern.compile("^/api/v1/runs/(\\d+)");
    private static final Pattern CREATED_RUN = Pattern.compile("/api/v1/runs/(\\d+)$");

    private final AuditLog audit;

    public AuditFilter(AuditLog audit) {
        this.audit = audit;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return READS.contains(request.getMethod()) || !path(request).startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        ContentCachingResponseWrapper answer = new ContentCachingResponseWrapper(response);
        try {
            chain.doFilter(request, answer);
        } finally {
            try {
                // A 401 has no actor: the key was missing or wrong (counted in kheya.api.unauthorized).
                if (answer.getStatus() != HttpServletResponse.SC_UNAUTHORIZED) {
                    Actors.current().ifPresent(actor -> record(actor, request, answer));
                }
            } catch (RuntimeException ex) {
                log.error("Could not write the audit entry for {} {}", request.getMethod(), path(request), ex);
            }
            answer.copyBodyToResponse();
        }
    }

    private void record(String actor, HttpServletRequest request, ContentCachingResponseWrapper answer) {
        String path = path(request);
        String jobName = null;
        Long runId = null;
        String action = path;
        Matcher job = JOB.matcher(path);
        if (job.find()) {
            jobName = job.group(1);
            action = "/api/v1/jobs/{jobName}" + path.substring(job.end());
        }
        Matcher run = RUN.matcher(path);
        if (run.find()) {
            runId = Long.valueOf(run.group(1));
            action = "/api/v1/runs/{id}" + path.substring(run.end());
        }
        String location = answer.getHeader("Location");
        Long created = null;
        if (location != null) {
            Matcher createdRun = CREATED_RUN.matcher(location);
            if (createdRun.find()) {
                created = Long.valueOf(createdRun.group(1));
            }
        }
        String details = (String) request.getAttribute(DETAILS);
        if (answer.getStatus() >= 400) {
            details = problemDetail(answer).orElse(details);
        } else if (created != null && runId != null) {
            details = details == null ? "started run " + created : details + "; started run " + created;
        }
        audit.record(actor, request.getMethod() + " " + action, jobName, created != null && runId == null ? created : runId,
                answer.getStatus(), details);
    }

    /** The {@code detail} of an RFC 9457 problem answer. */
    private static Optional<String> problemDetail(ContentCachingResponseWrapper answer) {
        byte[] body = answer.getContentAsByteArray();
        if (body.length == 0) {
            return Optional.empty();
        }
        try {
            Object detail = ConfigMapper.mapper().readValue(new String(body, StandardCharsets.UTF_8), Map.class)
                    .get("detail");
            return Optional.ofNullable(detail).map(String::valueOf);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private static String path(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        return context != null && !context.isEmpty() && uri.startsWith(context) ? uri.substring(context.length()) : uri;
    }
}
