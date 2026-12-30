package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.JobsReloadedEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Job definitions: reload them without restarting. */
@RestController
public class DefinitionController {

    private final JobRunner jobRunner;

    public DefinitionController(JobRunner jobRunner) {
        this.jobRunner = jobRunner;
    }

    /**
     * Reads the job definitions again and starts using them. All or nothing: if any definition
     * is invalid, nothing changes and the answer (422) lists every problem. Runs in progress
     * finish with the definition they started with; schedules are registered again.
     */
    @PostMapping("/api/v1/definitions/reload")
    public JobsReloadedEvent reload() {
        return jobRunner.reload();
    }
}
