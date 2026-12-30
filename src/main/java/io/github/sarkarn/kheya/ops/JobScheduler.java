package io.github.sarkarn.kheya.ops;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.JobSchedule;
import io.github.sarkarn.kheya.core.JobsReloadedEvent;
import io.github.sarkarn.kheya.core.RunOrigin;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.service.JobInstanceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.TriggerContext;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Starts jobs on their cron schedule, in the schedule's time zone (UTC by default). A schedule only
 * runs in the environments it lists, so the same definitions can be deployed everywhere. A slot
 * that finds its job still running is skipped, or queued if the job queues starts. With several
 * nodes, each slot is fired by one node: the first to take the slot's cluster lock, which it keeps
 * for at least {@link #SLOT_LOCK} so that nodes whose clocks run a little behind do not start the
 * job again once it has finished.
 *
 * <p>At startup and after a reload, a job with {@code "catchUp": true} whose latest slot within
 * its catch-up window passed while no run of it was running gets one run for that slot (trigger
 * CATCH_UP). One node does this.
 */
@Slf4j
@Component
public class JobScheduler {

    private final JobRunner runner;
    private final TaskScheduler scheduler;
    private final KheyaProperties properties;
    private final ClusterLocks locks;
    private final JobInstanceService runs;
    private final Clock clock;

    /** How long a node keeps a schedule slot's lock, at least. Cron fires once a second at most, but slots closer than this are merged. */
    static final Duration SLOT_LOCK = Duration.ofSeconds(30);

    @Autowired
    public JobScheduler(JobRunner runner, TaskScheduler scheduler, KheyaProperties properties, ClusterLocks locks,
                        JobInstanceService runs) {
        this(runner, scheduler, properties, locks, runs, Clock.systemUTC());
    }

    JobScheduler(JobRunner runner, TaskScheduler scheduler, KheyaProperties properties, ClusterLocks locks,
                 JobInstanceService runs, Clock clock) {
        this.runner = runner;
        this.scheduler = scheduler;
        this.properties = properties;
        this.locks = locks;
        this.runs = runs;
        this.clock = clock;
    }

    /** One node, no cluster locks. */
    JobScheduler(JobRunner runner, TaskScheduler scheduler, KheyaProperties properties, JobInstanceService runs,
                 Clock clock) {
        this(runner, scheduler, properties, ClusterLocks.local(), runs, clock);
    }

    private final List<ScheduledFuture<?>> registered = new ArrayList<>();

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!properties.scheduling().enabled()) {
            log.info("Job schedules are off (kheya.scheduling.enabled=false)");
            return;
        }
        List<String> scheduled = register();
        log.info("Scheduled {} job(s) in environment '{}': {}", scheduled.size(), properties.environment(), scheduled);
        catchUpOnce();
    }

    /** Definitions were reloaded: schedules may have been added, changed or removed. */
    @EventListener(JobsReloadedEvent.class)
    void reloaded() {
        if (properties.scheduling().enabled()) {
            List<String> scheduled = register();
            log.info("Rescheduled after reloading definitions: {}", scheduled);
            catchUpOnce();
        }
    }

    /**
     * Registers the schedules enabled in this environment, replacing any registered before.
     *
     * @return the names of the jobs scheduled
     */
    synchronized List<String> register() {
        registered.forEach(future -> future.cancel(false));
        registered.clear();
        String environment = properties.environment();
        List<String> scheduled = new ArrayList<>();
        for (JobFactory job : scheduledJobs()) {
            JobSchedule schedule = job.schedule();
            if (!schedule.enabledIn(environment)) {
                log.info("Job '{}' has a schedule, but not for environment '{}' (only {})", job.jobName(),
                        environment, schedule.enabledEnvironments());
                continue;
            }
            String jobName = job.jobName();
            SlotTrigger trigger = new SlotTrigger(schedule.cron(), schedule.zone());
            ScheduledFuture<?> future = scheduler.schedule(() -> fireOnce(jobName, trigger.currentSlot()), trigger);
            if (future != null) {
                registered.add(future);
            }
            scheduled.add(jobName);
        }
        return scheduled;
    }

    private List<JobFactory> scheduledJobs() {
        return runner.jobFactories().stream()
                .filter(job -> job.schedule() != null)
                .sorted(Comparator.comparing(JobFactory::jobName))
                .toList();
    }

    /** Fires the slot unless another node has. Starting a run is quick, so the lock is held for {@link #SLOT_LOCK}. */
    void fireOnce(String jobName, Instant slot) {
        try {
            if (!locks.runExclusively("schedule:" + jobName, Duration.ofMinutes(10), SLOT_LOCK, () -> fire(jobName, slot))) {
                log.debug("Another node fired the schedule of job '{}'", jobName);
            }
        } catch (RuntimeException ex) {
            log.error("The schedule of job '{}' could not take its lock", jobName, ex);
        }
    }

    void fire(String jobName, Instant slot) {
        runner.startAutomatically(jobName, RunTrigger.SCHEDULE, RunOrigin.slot(slot), false);
    }

    /** {@link #catchUp()} on one node at a time. */
    void catchUpOnce() {
        catchUpOnce(jobName -> true);
    }

    /**
     * A job, or with {@code jobName} null every job, was resumed: those that catch up run the
     * latest slot they missed while paused.
     */
    public void resumed(String jobName) {
        if (properties.scheduling().enabled()) {
            catchUpOnce(jobName == null ? name -> true : jobName::equals);
        }
    }

    private void catchUpOnce(Predicate<String> which) {
        try {
            locks.runExclusively("schedule-catch-up", Duration.ofMinutes(10), Duration.ZERO, () -> catchUp(which));
        } catch (RuntimeException ex) {
            log.error("Catching up missed schedule slots failed", ex);
        }
    }

    /**
     * Starts one CATCH_UP run for each job that catches up and whose latest slot within its
     * window passed with no run of the job running then or since. A slot skipped because the job
     * was still running is not caught up: that skip was on purpose. A job that has never run is
     * not caught up either: a job just added starts at its next slot, not at once.
     *
     * @return the names of the jobs started
     */
    List<String> catchUp() {
        return catchUp(jobName -> true);
    }

    List<String> catchUp(Predicate<String> which) {
        Instant now = clock.instant();
        String environment = properties.environment();
        List<String> started = new ArrayList<>();
        for (JobFactory job : scheduledJobs()) {
            JobSchedule schedule = job.schedule();
            if (!which.test(job.jobName()) || !schedule.catchUp() || !schedule.enabledIn(environment) || !job.enabled()) {
                continue;
            }
            Instant slot = schedule.latestSlot(now);
            if (slot == null || runs.ranSince(job.jobName(), slot) || runs.findLatestRun(job.jobName()).isEmpty()) {
                continue;
            }
            log.info("Job '{}' missed its slot at {}; catching up", job.jobName(), slot);
            if (runner.startAutomatically(job.jobName(), RunTrigger.CATCH_UP, RunOrigin.slot(slot), false).isPresent()) {
                started.add(job.jobName());
            }
        }
        return started;
    }

    /**
     * A cron trigger that remembers the slot it last scheduled, so the task it fires knows which
     * slot it is for. The scheduler asks for the next slot only after the task has run.
     */
    static final class SlotTrigger extends CronTrigger {

        private final AtomicReference<Instant> current = new AtomicReference<>();

        SlotTrigger(String cron, ZoneId zone) {
            super(cron, zone);
        }

        @Override
        public Instant nextExecution(TriggerContext context) {
            Instant next = super.nextExecution(context);
            current.set(next);
            return next;
        }

        Instant currentSlot() {
            return current.get();
        }
    }
}
