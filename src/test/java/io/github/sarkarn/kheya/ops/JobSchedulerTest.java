package io.github.sarkarn.kheya.ops;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.JobSchedule;
import io.github.sarkarn.kheya.core.RunOrigin;
import io.github.sarkarn.kheya.service.JobInstanceService;
import org.springframework.scheduling.support.SimpleTriggerContext;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.core.Task;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobSchedulerTest {

    /** Records schedules instead of running them. */
    static class RecordingScheduler extends ThreadPoolTaskScheduler {
        final List<Trigger> triggers = new ArrayList<>();
        final List<Runnable> tasks = new ArrayList<>();

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            tasks.add(task);
            triggers.add(trigger);
            return null;
        }
    }

    private final JobRunner runner = mock(JobRunner.class);
    private final JobInstanceService runs = mock(JobInstanceService.class);
    private final RecordingScheduler scheduler = new RecordingScheduler();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-29T10:00:00Z"), ZoneOffset.UTC);

    private JobScheduler scheduler(String environment) {
        return scheduler(environment, scheduler);
    }

    private JobScheduler scheduler(String environment, RecordingScheduler taskScheduler) {
        return new JobScheduler(runner, taskScheduler, in(environment), runs, clock);
    }

    private static JobFactory job(String code, JobSchedule schedule) {
        return new JobFactory() {
            @Override
            public String jobName() {
                return code;
            }

            @Override
            public JobSchedule schedule() {
                return schedule;
            }

            @Override
            public List<Task> createTasks() {
                return List.of();
            }
        };
    }

    private static KheyaProperties in(String environment) {
        return new KheyaProperties(environment,
                new KheyaProperties.TaskSettings(1, List.of(Duration.ZERO), 0, Duration.ZERO, true),
                new KheyaProperties.PoolSettings(1, 1, 1),
                new KheyaProperties.Definitions("classpath:job-definitions/"),
                new KheyaProperties.RunSettings(4, 100, Duration.ofMinutes(1), Duration.ofHours(6)),
                new KheyaProperties.Retention(Duration.ofDays(90), "-"),
                new KheyaProperties.Security(List.of()),
                new KheyaProperties.Notification("kheya@localhost"),
                new KheyaProperties.Scheduling(true),
                new KheyaProperties.CircuitBreakerSettings(true, 50, 10, 20, Duration.ofSeconds(60)));
    }

    @Test
    void aJobScheduledForDevAndProd_runsInDev_butNotInUat() {
        JobSchedule devAndProd = new JobSchedule("0 */30 * * * *", List.of("dev", "prod"));
        when(runner.jobFactories()).thenReturn(List.of(job("nightly", devAndProd), job("manual", null)));

        assertThat(scheduler("dev").register()).containsExactly("nightly");
        assertThat(scheduler.triggers).singleElement()
                .satisfies(trigger -> assertThat(((CronTrigger) trigger).getExpression()).isEqualTo("0 */30 * * * *"));

        RecordingScheduler uatScheduler = new RecordingScheduler();
        assertThat(scheduler("uat", uatScheduler).register()).isEmpty();
        assertThat(uatScheduler.triggers).isEmpty();
    }

    @Test
    void aScheduledRun_startsTheJob_forItsSlot_andASkipIsNotALaunchFailure() {
        when(runner.jobFactories()).thenReturn(List.of(job("nightly", new JobSchedule("0 0 * * * *", List.of("dev")))));
        scheduler("dev").register();
        JobScheduler.SlotTrigger trigger = (JobScheduler.SlotTrigger) scheduler.triggers.getFirst();
        Instant slot = trigger.nextExecution(new SimpleTriggerContext(clock));

        scheduler.tasks.getFirst().run();

        // The schedule never reports "already running" as a launch failure (refusalIsFailure false).
        verify(runner).startAutomatically("nightly", RunTrigger.SCHEDULE, RunOrigin.slot(slot), false);
        assertThat(slot).isEqualTo(Instant.parse("2026-12-29T11:00:00Z"));
    }

    @Test
    void aSchedule_runsInItsOwnTimeZone_acrossDaylightSaving() {
        JobSchedule london = new JobSchedule("0 0 2 * * *", true, List.of("dev"), "Europe/London", null, null);
        when(runner.jobFactories()).thenReturn(List.of(job("nightly", london)));
        scheduler("dev").register();
        CronTrigger trigger = (CronTrigger) scheduler.triggers.getFirst();

        Instant winter = trigger.nextExecution(new SimpleTriggerContext(
                Clock.fixed(Instant.parse("2026-01-15T12:00:00Z"), ZoneOffset.UTC)));
        Instant summer = trigger.nextExecution(new SimpleTriggerContext(
                Clock.fixed(Instant.parse("2026-07-15T12:00:00Z"), ZoneOffset.UTC)));

        assertThat(winter).isEqualTo(Instant.parse("2026-01-16T02:00:00Z")); // GMT
        assertThat(summer).isEqualTo(Instant.parse("2026-07-16T01:00:00Z")); // BST: 02:00 local
    }

    @Test
    void anUnknownTimeZone_isRefusedWhenTheDefinitionLoads() {
        assertThatThrownBy(() -> new JobSchedule("0 0 2 * * *", true, List.of("dev"), "Mars/Olympus", null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("schedule.timeZone: unknown time zone 'Mars/Olympus'");
    }

    @Test
    void catchUp_runsTheLatestMissedSlot_once_andNotASlotThatARunCovered_norAJobThatNeverRan() {
        JobSchedule nightly = new JobSchedule("0 0 2 * * *", true, List.of("dev"), null, true, null);
        JobSchedule notCatchingUp = new JobSchedule("0 0 2 * * *", List.of("dev"));
        when(runner.jobFactories()).thenReturn(List.of(job("missed", nightly), job("covered", nightly),
                job("plain", notCatchingUp), job("brandNew", nightly)));
        Instant slot = Instant.parse("2026-12-29T02:00:00Z");
        when(runs.ranSince("missed", slot)).thenReturn(false);
        when(runs.ranSince("covered", slot)).thenReturn(true);
        when(runs.ranSince("brandNew", slot)).thenReturn(false);
        when(runs.findLatestRun("missed")).thenReturn(java.util.Optional.of(new JobInstance()));
        when(runs.findLatestRun("brandNew")).thenReturn(java.util.Optional.empty());
        when(runner.startAutomatically(any(), any(), any(), anyBoolean()))
                .thenReturn(java.util.Optional.of(new JobRunner.StartedRun(7L, null)));

        assertThat(scheduler("dev").catchUp()).containsExactly("missed");

        verify(runner).startAutomatically("missed", RunTrigger.CATCH_UP, RunOrigin.slot(slot), false);
        verify(runner, never()).startAutomatically(eq("covered"), any(), any(), anyBoolean());
        verify(runner, never()).startAutomatically(eq("plain"), any(), any(), anyBoolean());
        verify(runner, never()).startAutomatically(eq("brandNew"), any(), any(), anyBoolean());
    }

    @Test
    void catchUp_looksBackOnlyAsFarAsItsWindow() {
        JobSchedule weekly = new JobSchedule("0 0 2 * * MON", true, List.of("dev"), null, true, "PT12H");
        when(runner.jobFactories()).thenReturn(List.of(job("weekly", weekly)));

        // The last Monday 02:00 (2026-12-28) is more than 12 hours before the clock (2026-12-29T10:00Z).
        assertThat(scheduler("dev").catchUp()).isEmpty();
        verify(runner, never()).startAutomatically(any(), any(), any(), anyBoolean());
        assertThat(weekly.latestSlot(clock.instant())).isNull();
        assertThat(new JobSchedule("0 0 2 * * MON", true, List.of("dev"), null, true, "P2D")
                .latestSlot(clock.instant())).isEqualTo(Instant.parse("2026-12-28T02:00:00Z"));
    }

    @Test
    void aBadCron_isRefusedWhenTheDefinitionLoads() {
        assertThatThrownBy(() -> new JobSchedule("every night", List.of("dev")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("schedule.cron 'every night' is not valid");
    }

    /** A clock the test moves on. */
    static final class MovingClock extends Clock {
        Instant now;

        MovingClock(Instant now) {
            this.now = now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void aFixedDelayJob_startsADelayAfterStartup_thenADelayAfterEachRunEnded_neverDuringARun() {
        Instant startup = Instant.parse("2026-12-29T10:00:00Z");
        MovingClock time = new MovingClock(startup);
        JobSchedule everyMinute = new JobSchedule(null, true, List.of("dev"), null, null, null, "PT1M");
        when(runner.jobFactories()).thenReturn(List.of(job("poller", everyMinute)));
        JobScheduler jobs = new JobScheduler(runner, scheduler, in("dev"), runs, time);
        assertThat(jobs.register()).containsExactly("poller");
        Trigger trigger = scheduler.triggers.getFirst();
        Runnable fire = scheduler.tasks.getFirst();
        when(runs.runningRunId("poller")).thenReturn(java.util.Optional.empty());
        when(runs.lastEndTime("poller")).thenReturn(java.util.Optional.empty());

        // First run: a minute after startup.
        assertThat(trigger.nextExecution(new SimpleTriggerContext(time))).isEqualTo(startup.plusSeconds(60));
        time.now = startup.plusSeconds(60);
        fire.run();
        verify(runner).startAutomatically("poller", RunTrigger.SCHEDULE, RunOrigin.NONE, false);

        // The run takes two minutes: while it runs, the schedule only looks again shortly.
        when(runs.runningRunId("poller")).thenReturn(java.util.Optional.of(1L));
        Instant attempted = time.now;
        assertThat(trigger.nextExecution(new SimpleTriggerContext(attempted, attempted, attempted)))
                .isEqualTo(attempted.plus(JobScheduler.FIXED_DELAY_POLL));

        // It ended at 10:03: the next run is due at 10:04, one minute later.
        Instant ended = startup.plusSeconds(180);
        time.now = ended.plusSeconds(2);
        when(runs.runningRunId("poller")).thenReturn(java.util.Optional.empty());
        when(runs.lastEndTime("poller")).thenReturn(java.util.Optional.of(ended));
        assertThat(trigger.nextExecution(new SimpleTriggerContext(attempted, attempted, attempted)))
                .isEqualTo(ended.plusSeconds(60));

        // A node whose trigger fires early (another node ran the job meanwhile) starts nothing.
        fire.run();
        verify(runner, org.mockito.Mockito.times(1)).startAutomatically(any(), any(), any(), anyBoolean());
        time.now = ended.plusSeconds(60);
        fire.run();
        verify(runner, org.mockito.Mockito.times(2)).startAutomatically("poller", RunTrigger.SCHEDULE, RunOrigin.NONE, false);
    }

    @Test
    void fixedDelay_refusesCronCatchUpAndTinyDelays() {
        assertThatThrownBy(() -> new JobSchedule("0 * * * * *", true, List.of("dev"), null, null, null, "PT1M"))
                .hasMessageContaining("both cron and fixedDelay");
        assertThatThrownBy(() -> new JobSchedule(null, true, List.of("dev"), null, true, null, "PT1M"))
                .hasMessageContaining("not to fixedDelay");
        assertThatThrownBy(() -> new JobSchedule(null, true, List.of("dev"), null, null, null, "PT0.5S"))
                .hasMessageContaining("at least PT1S");
        assertThatThrownBy(() -> new JobSchedule(null, true, List.of("dev"), null, null, null, "ten minutes"))
                .hasMessageContaining("not an ISO-8601 duration");
        assertThatThrownBy(() -> new JobSchedule(null, true, List.of("dev"), null, null, null, null))
                .hasMessageContaining("cron or schedule.fixedDelay is required");
    }
}
