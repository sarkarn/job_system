package com.nns.job.system.ops;

import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.RunOptions;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.error.JobAlreadyRunningException;
import com.nns.job.system.core.error.JobInactiveException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Starts jobs on their cron schedule (UTC). A schedule only runs in the environments it lists, so
 * the same definitions can be deployed everywhere. A run that finds its job still running from
 * the last time is skipped.
 */
@Slf4j
@Component
public class JobScheduler {

    private final JobRunner runner;
    private final TaskScheduler scheduler;
    private final JobSystemProperties properties;

    public JobScheduler(JobRunner runner, TaskScheduler scheduler, JobSystemProperties properties) {
        this.runner = runner;
        this.scheduler = scheduler;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!properties.scheduling().enabled()) {
            log.info("Job schedules are off (job-system.scheduling.enabled=false)");
            return;
        }
        List<String> scheduled = register();
        log.info("Scheduled {} job(s) in environment '{}': {}", scheduled.size(), properties.environment(), scheduled);
    }

    /** Registers the schedules enabled in this environment. @return the codes of the jobs scheduled */
    List<String> register() {
        String environment = properties.environment();
        List<String> scheduled = new ArrayList<>();
        List<JobFactory> jobs = runner.jobFactories().stream()
                .filter(job -> job.schedule() != null)
                .sorted(Comparator.comparing(JobFactory::jobCode))
                .toList();
        for (JobFactory job : jobs) {
            JobSchedule schedule = job.schedule();
            if (!schedule.enabledIn(environment)) {
                log.info("Job '{}' has a schedule, but not for environment '{}' (only {})", job.jobCode(),
                        environment, schedule.enabledEnvironments());
                continue;
            }
            String code = job.jobCode();
            scheduler.schedule(() -> fire(code), new CronTrigger(schedule.cron(), ZoneOffset.UTC));
            scheduled.add(code);
        }
        return scheduled;
    }

    void fire(String jobCode) {
        try {
            JobRunner.StartedRun run = runner.start(jobCode, RunTrigger.SCHEDULE, RunOptions.NONE);
            log.info("Schedule started run {} of job '{}'", run.runId(), jobCode);
        } catch (JobAlreadyRunningException ex) {
            log.warn("Skipped the scheduled run of job '{}': {}", jobCode, ex.getMessage());
        } catch (JobInactiveException ex) {
            log.info("Skipped the scheduled run of job '{}': it is switched off", jobCode);
        } catch (RuntimeException ex) {
            log.error("The scheduled run of job '{}' could not start", jobCode, ex);
        }
    }
}
