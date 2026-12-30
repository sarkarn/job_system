package io.github.sarkarn.kheya.ops;

import com.jayway.jsonpath.JsonPath;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.JobTaskResult;
import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunListener;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.TaskFactory;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.service.JobInstanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Phase 6: queued starts, chain reactions, launch failures, catch-up queries and job statistics. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "kheya.definitions.location=classpath:run-control-definitions/")
class RunControlTest {

    /** Each run's task waits for a permit; the ids of the runs that started are recorded. */
    static class QueueJob implements TaskFactory {
        static final Semaphore permits = new Semaphore(0);
        static final BlockingQueue<Long> started = new LinkedBlockingQueue<>();

        @Override
        public List<Task> createTasks() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Task> createTasks(RunContext run) {
            return List.of(new Task(null) {
                @Override
                public JobTaskResult execute() throws Exception {
                    started.add(run.jobInstanceId());
                    permits.acquire();
                    return new JobTaskResult();
                }
            });
        }
    }

    static class QuickJob implements TaskFactory {
        @Override
        public List<Task> createTasks() {
            return List.of(new Task(null) {
                @Override
                public JobTaskResult execute() {
                    return JobTaskResult.records(5, 5, 0);
                }
            });
        }
    }

    /** Records automatic starts that could not happen. */
    static class LaunchFailures implements RunListener {
        final List<String> failures = new CopyOnWriteArrayList<>();

        @Override
        public void launchFailed(String jobName, JobFactory job, RunTrigger trigger, String reason) {
            failures.add(jobName + " " + trigger + ": " + reason);
        }
    }

    @TestConfiguration
    static class Jobs {
        @Bean
        QueueJob queueJob() {
            return new QueueJob();
        }

        @Bean
        QuickJob quickJob() {
            return new QuickJob();
        }

        @Bean
        LaunchFailures launchFailures() {
            return new LaunchFailures();
        }
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    JobInstanceService runs;
    @Autowired
    JobRunner runner;
    @Autowired
    StaleRunSweeper sweeper;
    @Autowired
    LaunchFailures launchFailures;

    @AfterEach
    void releaseEverything() {
        QueueJob.permits.release(100);
    }

    private long start(String path, int expectedStatus, String expectedRunStatus) throws Exception {
        MvcResult result = mockMvc.perform(post(path))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.status").value(expectedRunStatus))
                .andReturn();
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.runId")).longValue();
    }

    private String statusOf(long runId) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/runs/{id}", runId)).andReturn().getResponse()
                .getContentAsString(), "$.status");
    }

    private String waitForEnd(long runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            String status = statusOf(runId);
            if (!"RUNNING".equals(status) && !"QUEUED".equals(status)) {
                return status;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("run " + runId + " did not end");
    }

    private List<Long> runsOf(String jobName) {
        return jdbc.queryForList("SELECT id FROM job_instance WHERE job_name = ? ORDER BY id", Long.class, jobName);
    }

    @Test
    void startsWhileTheJobRuns_areQueued_upToItsLimit_andRunInTurn_thenChain() throws Exception {
        QueueJob.permits.drainPermits();
        QueueJob.started.clear();
        long first = start("/api/v1/jobs/QueueJob/runs", 202, "RUNNING");
        assertThat(QueueJob.started.poll(10, TimeUnit.SECONDS)).isEqualTo(first);

        long second = start("/api/v1/jobs/QueueJob/runs", 202, "QUEUED");
        long third = start("/api/v1/jobs/QueueJob/runs", 202, "QUEUED");
        mockMvc.perform(post("/api/v1/jobs/QueueJob/runs"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Job 'QueueJob' is already running (run " + first
                        + ") and its queue is full (queueLimit 2)"));
        mockMvc.perform(get("/api/v1/jobs/QueueJob")).andExpect(jsonPath("$.queuedRuns").value(2));

        // A queued run is cancelled at once, without running.
        mockMvc.perform(post("/api/v1/runs/{id}/cancel", third)).andExpect(status().isAccepted());
        assertThat(statusOf(third)).isEqualTo("CANCELLED");

        QueueJob.permits.release();
        assertThat(QueueJob.started.poll(10, TimeUnit.SECONDS)).isEqualTo(second);
        assertThat(waitForEnd(first)).isEqualTo("SUCCEEDED");
        QueueJob.permits.release();
        assertThat(waitForEnd(second)).isEqualTo("SUCCEEDED");
        assertThat(QueueJob.started).isEmpty();
        mockMvc.perform(get("/api/v1/jobs/QueueJob")).andExpect(jsonPath("$.queuedRuns").doesNotExist());

        // Each successful run started AfterQueue, and the runs point at each other.
        List<Long> chained = jdbc.queryForList("SELECT id FROM job_instance WHERE triggered_by_run_id IN (?, ?) ORDER BY id",
                Long.class, first, second);
        assertThat(chained).hasSize(2);
        for (Long run : chained) {
            waitForEnd(run);
        }
        mockMvc.perform(get("/api/v1/runs/{id}", first))
                .andExpect(jsonPath("$.triggeredRuns[0]").value(chained.getFirst()));
        mockMvc.perform(get("/api/v1/runs/{id}", chained.getFirst()))
                .andExpect(jsonPath("$.trigger").value("CHAIN"))
                .andExpect(jsonPath("$.triggeredByRunId").value(first))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        mockMvc.perform(get("/api/v1/runs/{id}", third)).andExpect(jsonPath("$.triggeredRuns").doesNotExist());
    }

    @Test
    void aQueuedRunThatNeverStarted_isNotResumable_andDoesNotHideTheRunBeforeIt() throws Exception {
        QueueJob.permits.drainPermits();
        QueueJob.started.clear();
        long first = start("/api/v1/jobs/QueueJob/runs", 202, "RUNNING");
        assertThat(QueueJob.started.poll(10, TimeUnit.SECONDS)).isEqualTo(first);
        long queued = start("/api/v1/jobs/QueueJob/runs", 202, "QUEUED");
        mockMvc.perform(post("/api/v1/runs/{id}/cancel", queued)).andExpect(status().isAccepted());
        mockMvc.perform(post("/api/v1/runs/{id}/cancel", first)).andExpect(status().isAccepted());
        assertThat(waitForEnd(first)).isEqualTo("CANCELLED");

        mockMvc.perform(post("/api/v1/runs/{id}/resume", queued))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("it never started")));
        // The cancelled queued run is newer, but it never ran: the first run is still the latest.
        assertThat(runs.findLatestRun("QueueJob")).get().extracting(JobInstance::getId).isEqualTo(first);
    }

    @Test
    void waitingForAQueuedRunThatEndedElsewhere_endsAtTheNextSweep() throws Exception {
        QueueJob.permits.drainPermits();
        QueueJob.started.clear();
        long first = start("/api/v1/jobs/QueueJob/runs", 202, "RUNNING");
        assertThat(QueueJob.started.poll(10, TimeUnit.SECONDS)).isEqualTo(first);
        JobRunner.StartedRun queued = runner.start("QueueJob", RunTrigger.API, io.github.sarkarn.kheya.core.RunOptions.NONE);
        assertThat(queued.queued()).isTrue();

        // As if another node cancelled it: the row changes, but this node is not told.
        runs.endQueued(queued.runId(), io.github.sarkarn.kheya.core.RunStatus.CANCELLED, "cancelled elsewhere");
        assertThat(queued.completion().isDone()).isFalse();
        sweeper.sweep();
        assertThat(JobRunner.await(queued).getStatus()).isEqualTo(io.github.sarkarn.kheya.core.RunStatus.CANCELLED);

        QueueJob.permits.release();
        assertThat(waitForEnd(first)).isEqualTo("SUCCEEDED");
    }

    @Test
    void aChainToADisabledJob_isALaunchFailure() throws Exception {
        launchFailures.failures.clear();

        long run = start("/api/v1/jobs/ChainToDisabled/runs", 202, "RUNNING");
        assertThat(waitForEnd(run)).isEqualTo("SUCCEEDED");

        assertThat(launchFailures.failures).containsExactly("Disabled CHAIN: Job 'Disabled' is not active");
        assertThat(runsOf("Disabled")).isEmpty();
    }

    @Test
    void theSweeper_startsAQueuedRunThatHoldsItsJob_whenNobodyStartedIt() throws Exception {
        // As if a node handed the job to a queued run and stopped before starting it.
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO job_instance (job_name, status, trigger_source, environment, start_time,"
                + " last_updated_date) VALUES ('AfterQueue', 'QUEUED', 'API', 'test', ?, ?)", now, now);
        Long queued = jdbc.queryForObject("SELECT MAX(id) FROM job_instance", Long.class);
        jdbc.update("INSERT INTO job_lock (job_name, run_id, claimed_at) VALUES ('AfterQueue', ?, ?)", queued, now);

        sweeper.sweep();

        assertThat(waitForEnd(queued)).isEqualTo("SUCCEEDED");
        mockMvc.perform(get("/api/v1/runs/{id}", queued)).andExpect(jsonPath("$.recordsLoaded").value(5));
        assertThat(runs.runningRunId("AfterQueue")).isEmpty();
    }

    @Test
    void aSlotCountsAsRun_ifARunWasGoingThenOrStartedSince() {
        Instant slot = Instant.parse("2026-12-29T02:00:00Z");
        String job = "CatchUpProbe";
        insertRun(job, "SUCCEEDED", slot.minusSeconds(7200), slot.minusSeconds(3600));
        assertThat(runs.ranSince(job, slot)).isFalse();

        insertRun(job, "SUCCEEDED", slot.minusSeconds(60), slot.plusSeconds(60)); // running at the slot
        assertThat(runs.ranSince(job, slot)).isTrue();

        jdbc.update("INSERT INTO job_instance (job_name, status, trigger_source, environment, dry_run, start_time,"
                + " end_time) VALUES ('CatchUpProbe2', 'SUCCEEDED', 'API', 'test', TRUE, ?, ?)",
                Timestamp.from(slot.plusSeconds(60)), Timestamp.from(slot.plusSeconds(120)));
        assertThat(runs.ranSince("CatchUpProbe2", slot)).as("a dry run does not cover a slot").isFalse();
        insertRun("CatchUpProbe2", "RUNNING", slot.plusSeconds(600), null);
        assertThat(runs.ranSince("CatchUpProbe2", slot)).isTrue();
        jdbc.update("UPDATE job_instance SET status = 'FAILED', end_time = start_time WHERE job_name = 'CatchUpProbe2'");
    }

    private void insertRun(String job, String status, Instant start, Instant end) {
        jdbc.update("INSERT INTO job_instance (job_name, status, trigger_source, environment, start_time, end_time,"
                        + " last_updated_date) VALUES (?, ?, 'SCHEDULE', 'test', ?, ?, ?)", job, status,
                Timestamp.from(start), end == null ? null : Timestamp.from(end), Timestamp.from(start));
    }

    @Test
    void stats_summariseTheLastRuns_andWebhookCredentialsAreMasked() throws Exception {
        for (int i = 0; i < 3; i++) {
            JobRunner.await(runner.start("StatsJob", RunTrigger.API, io.github.sarkarn.kheya.core.RunOptions.NONE));
        }

        mockMvc.perform(get("/api/v1/jobs/StatsJob/stats").param("last", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runs").value(2))
                .andExpect(jsonPath("$.byStatus.SUCCEEDED").value(2))
                .andExpect(jsonPath("$.successRate").value(1.0))
                .andExpect(jsonPath("$.averageRecordsLoaded").value(5.0))
                .andExpect(jsonPath("$.lastSucceededAt").isNotEmpty());

        mockMvc.perform(get("/api/v1/jobs/StatsJob"))
                .andExpect(jsonPath("$.notification.webhooks[0].url").value("https://hooks.example.com/runs?token=******"))
                .andExpect(jsonPath("$.notification.webhooks[0].headers.Authorization").value("******"))
                .andExpect(jsonPath("$.notification.webhooks[0].headers.X-Hook-Key.secret").value("hook-key"))
                .andExpect(jsonPath("$.definition.notification.webhooks[0].headers.Authorization").value("******"));
    }
}
