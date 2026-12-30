package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.audit.AuditEntry;
import io.github.sarkarn.kheya.audit.AuditLog;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/** The audit log: who changed what through the API. Needs an ADMIN key. */
@RestController
public class AuditController {

    static final int MAX_ENTRIES = 1000;

    private final AuditLog audit;

    public AuditController(AuditLog audit) {
        this.audit = audit;
    }

    /** GET /api/v1/audit?jobName=&since=&limit=100: the latest entries, newest first. */
    @GetMapping("/api/v1/audit")
    public List<AuditEntry> entries(@RequestParam(required = false) String jobName,
                                    @RequestParam(required = false) Instant since,
                                    @RequestParam(defaultValue = "100") int limit) {
        return audit.find(jobName, since, Math.clamp(limit, 1, MAX_ENTRIES));
    }
}
