package com.nns.job.system.ops;

import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.RunOptions;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.Task;
import com.nns.job.system.core.error.JobAlreadyRunningException;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;

import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
    private final RecordingScheduler scheduler = new RecordingScheduler();

    private static JobFactory job(String code, JobSchedule schedule) {
        return new JobFactory() {
            @Override
            public String jobCode() {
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

    private static JobSystemProperties in(String environment) {
        return new JobSystemProperties(environment,
                new JobSystemProperties.TaskSettings(1, List.of(Duration.ZERO), 0, Duration.ZERO, true),
                new JobSystemProperties.PoolSettings(1, 1, 1),
                new JobSystemProperties.Definitions("classpath:job-definitions/"),
                new JobSystemProperties.RunSettings(4, 100, Duration.ofMinutes(1), Duration.ofHours(6)),
                new JobSystemProperties.Retention(Duration.ofDays(90), "-"),
                new JobSystemProperties.Security(List.of()),
                new JobSystemProperties.Notification("job-system@localhost"),
                new JobSystemProperties.Scheduling(true),
                new JobSystemProperties.CircuitBreakerSettings(true, 50, 10, 20, Duration.ofSeconds(60)));
    }

    @Test
    void aJobScheduledForDevAndProd_runsInDev_butNotInUat() {
        JobSchedule devAndProd = new JobSchedule("0 */30 * * * *", List.of("dev", "prod"));
        when(runner.jobFactories()).thenReturn(List.of(job("nightly", devAndProd), job("manual", null)));

        assertThat(new JobScheduler(runner, scheduler, in("dev")).register()).containsExactly("nightly");
        assertThat(scheduler.triggers).singleElement().isEqualTo(new CronTrigger("0 */30 * * * *", ZoneOffset.UTC));

        RecordingScheduler uatScheduler = new RecordingScheduler();
        assertThat(new JobScheduler(runner, uatScheduler, in("uat")).register()).isEmpty();
        assertThat(uatScheduler.triggers).isEmpty();
    }

    @Test
    void aScheduledRun_startsTheJob_andSkipsItIfStillRunning() {
        when(runner.jobFactories()).thenReturn(List.of(job("nightly", new JobSchedule("0 0 * * * *", List.of("dev")))));
        when(runner.start("nightly", RunTrigger.SCHEDULE, RunOptions.NONE))
                .thenReturn(new JobRunner.StartedRun(1L, null))
                .thenThrow(new JobAlreadyRunningException("nightly", 1L));
        new JobScheduler(runner, scheduler, in("dev")).register();

        scheduler.tasks.getFirst().run();
        scheduler.tasks.getFirst().run(); // logged and skipped, not thrown

        verify(runner, org.mockito.Mockito.times(2)).start(any(), any(), any());
    }

    @Test
    void aBadCron_isRefusedWhenTheDefinitionLoads() {
        assertThatThrownBy(() -> new JobSchedule("every night", List.of("dev")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("schedule.cron 'every night' is not valid");
    }
}
