package io.github.sarkarn.kheya.audit;

import java.time.Instant;

/**
 * One change made through the API, or refused because the key's role does not allow it.
 *
 * @param action  the request, with its variable parts named: {@code POST /api/v1/jobs/{jobName}/runs}
 * @param outcome the HTTP status of the answer
 * @param details what the request changed, or why it was refused; never record data or keys
 */
public record AuditEntry(Long id, Instant auditedAt, String actor, String action, String jobName, Long runId,
                         int outcome, String details) {
}
