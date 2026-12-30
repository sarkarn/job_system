package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.error.JobNotFoundException;
import io.github.sarkarn.kheya.ops.JobScheduler;
import io.github.sarkarn.kheya.security.Actors;
import io.github.sarkarn.kheya.security.AuditFilter;
import io.github.sarkarn.kheya.service.PauseService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Pausing schedules at run time: the whole scheduler, or one job. A paused job is not started by
 * its schedule, by catch-up or by a chain, but can still be started through the API. Resuming a
 * job that catches up runs the slot it missed while paused.
 */
@Slf4j
@RestController
public class PauseController {

    /** The optional body of a pause: why. */
    public record PauseRequest(String reason) {
    }

    /** The answer to a pause or resume, and GET /api/v1/scheduler. */
    public record PauseState(String jobName, boolean paused, PauseService.Pause pause) {
    }

    private final PauseService pauses;
    private final JobRunner jobRunner;
    private final ObjectProvider<JobScheduler> scheduler;

    public PauseController(PauseService pauses, JobRunner jobRunner, ObjectProvider<JobScheduler> scheduler) {
        this.pauses = pauses;
        this.jobRunner = jobRunner;
        this.scheduler = scheduler;
    }

    @GetMapping("/api/v1/scheduler")
    public PauseState scheduler() {
        return state(null);
    }

    @PostMapping("/api/v1/scheduler/pause")
    public PauseState pauseScheduler(@RequestBody(required = false) PauseRequest request, HttpServletRequest http) {
        return pause(null, request, http);
    }

    @PostMapping("/api/v1/scheduler/resume")
    public PauseState resumeScheduler() {
        return resume(null);
    }

    @PostMapping("/api/v1/jobs/{jobName}/pause")
    public PauseState pauseJob(@PathVariable String jobName, @RequestBody(required = false) PauseRequest request,
                               HttpServletRequest http) {
        known(jobName);
        return pause(jobName, request, http);
    }

    @PostMapping("/api/v1/jobs/{jobName}/resume")
    public PauseState resumeJob(@PathVariable String jobName) {
        known(jobName);
        return resume(jobName);
    }

    private PauseState pause(String jobName, PauseRequest request, HttpServletRequest http) {
        String reason = request == null ? null : request.reason();
        String by = Actors.current().orElse(Actors.ANONYMOUS);
        if (pauses.pause(jobName, by, reason)) {
            log.warn("{} paused by {}{}", what(jobName), by, reason == null || reason.isBlank() ? "" : ": " + reason);
            if (reason != null && !reason.isBlank()) {
                http.setAttribute(AuditFilter.DETAILS, "reason: " + reason);
            }
        } else {
            http.setAttribute(AuditFilter.DETAILS, "already paused");
        }
        return state(jobName);
    }

    private PauseState resume(String jobName) {
        if (pauses.resume(jobName)) {
            log.warn("{} resumed by {}", what(jobName), Actors.current().orElse(Actors.ANONYMOUS));
            JobScheduler jobs = scheduler.getIfAvailable();
            if (jobs != null) {
                jobs.resumed(jobName);
            }
        }
        return state(jobName);
    }

    private PauseState state(String jobName) {
        PauseService.Pause pause = jobName == null ? pauses.schedulerPause().orElse(null)
                : pauses.pauseOf(jobName).orElse(null);
        return new PauseState(jobName, pause != null, pause);
    }

    private void known(String jobName) {
        if (jobRunner.jobFactory(jobName).isEmpty()) {
            throw new JobNotFoundException(jobName);
        }
    }

    private static String what(String jobName) {
        return jobName == null ? "The scheduler" : "Job '" + jobName + "'";
    }
}
