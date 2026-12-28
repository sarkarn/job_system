package com.nns.job.system.ops;

import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.RunOptions;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.JobsReloadedEvent;
import com.nns.job.system.core.error.JobAlreadyRunningException;
import com.nns.job.system.core.error.JobInactiveException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ScheduledFuture;

/**
 * Starts jobs on their cron schedule (UTC). A schedule only runs in the environments it lists, so
 * the same definitions can be deployed everywhere. A run that finds its job still running from
 * the last time is skipped. With several nodes, each slot is fired by one node: the first to take
 * the slot's cluster lock, which it keeps for at least {@link #SLOT_LOCK} so that nodes whose
 * clocks run a little behind do not start the job again once it has finished.
 */
@Slf4j
@Component
public class JobScheduler {

    private final JobRunner runner;
    private final TaskScheduler scheduler;
    private final JobSystemProperties properties;
    private final ClusterLocks locks;

    /** How long a node keeps a schedule slot's lock, at least. Cron fires once a second at most, but slots closer than this are merged. */
    static final Duration SLOT_LOCK = Duration.ofSeconds(30);

    @Autowired
    public JobScheduler(JobRunner runner, TaskScheduler scheduler, JobSystemProperties properties, ClusterLocks locks) {
        this.runner = runner;
        this.scheduler = scheduler;
        this.properties = properties;
        this.locks = locks;
    }

    /** One node, no cluster locks. */
    JobScheduler(JobRunner runner, TaskScheduler scheduler, JobSystemProperties properties) {
        this(runner, scheduler, properties, ClusterLocks.local());
    }

    private final List<ScheduledFuture<?>> registered = new ArrayList<>();

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!properties.scheduling().enabled()) {
            log.info("Job schedules are off (job-system.scheduling.enabled=false)");
            return;
        }
        List<String> scheduled = register();
        log.info("Scheduled {} job(s) in environment '{}': {}", scheduled.size(), properties.environment(), scheduled);
    }

    /** Definitions were reloaded: schedules may have been added, changed or removed. */
    @EventListener(JobsReloadedEvent.class)
    void reloaded() {
        if (properties.scheduling().enabled()) {
            List<String> scheduled = register();
            log.info("Rescheduled after reloading definitions: {}", scheduled);
        }
    }

    /**
     * Registers the schedules enabled in this environment, replacing any registered before.
     *
     * @return the codes of the jobs scheduled
     */
    synchronized List<String> register() {
        registered.forEach(future -> future.cancel(false));
        registered.clear();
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
            ScheduledFuture<?> future = scheduler.schedule(() -> fireOnce(code), new CronTrigger(schedule.cron(), ZoneOffset.UTC));
            if (future != null) {
                registered.add(future);
            }
            scheduled.add(code);
        }
        return scheduled;
    }

    /** Fires the slot unless another node has. Starting a run is quick, so the lock is held for {@link #SLOT_LOCK}. */
    void fireOnce(String jobCode) {
        try {
            if (!locks.runExclusively("schedule:" + jobCode, Duration.ofMinutes(10), SLOT_LOCK, () -> fire(jobCode))) {
                log.debug("Another node fired the schedule of job '{}'", jobCode);
            }
        } catch (RuntimeException ex) {
            log.error("The schedule of job '{}' could not take its lock", jobCode, ex);
        }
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
