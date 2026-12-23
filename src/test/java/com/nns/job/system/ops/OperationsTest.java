package com.nns.job.system.ops;

import com.jayway.jsonpath.JsonPath;
import com.nns.job.system.ApiRuns;
import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.AbandonedRuns;
import com.nns.job.system.core.ActiveRuns;
import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobTaskResult;
import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.Task;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.repository.JobInstanceRepository;
import com.nns.job.system.db.repository.JobRepository;
import com.nns.job.system.service.JobInstanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Phase 4: asynchronous runs, one run per job, cancel, the watchdog, retention and the job API. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OperationsTest {

    /** One task that waits until released (or interrupted). */
    static class BlockingJob implements JobFactory {
        static final String JOB_CODE = "BlockingJob";
        static volatile CountDownLatch started = new CountDownLatch(1);
        static volatile CountDownLatch release = new CountDownLatch(1);

        @Override
        public String jobCode() {
            return JOB_CODE;
        }

        @Override
        public List<Task> createTasks() {
            return List.of(new Task(null) {
                @Override
                public JobTaskResult execute() throws Exception {
                    started.countDown();
                    release.await();
                    return JobTaskResult.records(3, 3, 0);
                }
            });
        }
    }

    /** Never run; its JOB row holds the runs the retention test makes up. */
    static class RetentionJob implements JobFactory {
        @Override
        public String jobCode() {
            return "RetentionJob";
        }

        @Override
        public List<Task> createTasks() {
            return List.of();
        }
    }

    @TestConfiguration
    static class Jobs {
        @Bean
        BlockingJob blockingJob() {
            return new BlockingJob();
        }

        @Bean
        RetentionJob retentionJob() {
            return new RetentionJob();
        }
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    JobRepository jobRepository;
    @Autowired
    JobInstanceRepository jobInstanceRepository;
    @Autowired
    JobInstanceService runs;
    @Autowired
    ActiveRuns activeRuns;
    @Autowired
    AbandonedRuns abandonedRuns;
    @Autowired
    StaleRunSweeper sweeper;
    @Autowired
    RetentionCleaner retention;
    @Autowired
    TaskScheduler scheduler;
    @Autowired
    JobSystemProperties properties;

    @AfterEach
    void releaseBlockedRuns() {
        BlockingJob.release.countDown();
    }

    private long startBlocking() throws Exception {
        BlockingJob.started = new CountDownLatch(1);
        BlockingJob.release = new CountDownLatch(1);
        MvcResult started = mockMvc.perform(post("/api/jobs/{code}/runs", BlockingJob.JOB_CODE))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andReturn();
        long runId = ((Number) JsonPath.read(started.getResponse().getContentAsString(), "$.runId")).longValue();
        assertThat(started.getResponse().getHeader("Location")).isEqualTo("/api/runs/" + runId);
        assertThat(BlockingJob.started.await(10, TimeUnit.SECONDS)).isTrue();
        return runId;
    }

    private String waitForEnd(long runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            String status = JsonPath.read(mockMvc.perform(get("/api/runs/{id}", runId)).andReturn()
                    .getResponse().getContentAsString(), "$.status");
            if (!"RUNNING".equals(status)) {
                return status;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("run " + runId + " did not end");
    }

    @Test
    void startingARunningJob_returns409_untilItEnds() throws Exception {
        long runId = startBlocking();

        mockMvc.perform(post("/api/jobs/{code}/runs", BlockingJob.JOB_CODE))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.runningRunId").value(runId))
                .andExpect(jsonPath("$.runningRun").value("/api/runs/" + runId));
        mockMvc.perform(get("/api/jobs/{code}", BlockingJob.JOB_CODE))
                .andExpect(jsonPath("$.runningRunId").value(runId));
        mockMvc.perform(get("/api/runs/{id}", runId))
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.tasks[0].status").value("RUNNING"));

        BlockingJob.release.countDown();
        assertThat(waitForEnd(runId)).isEqualTo("SUCCEEDED");
        ApiRuns.finished(mockMvc, post("/api/jobs/{code}/runs", BlockingJob.JOB_CODE))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.recordsLoaded").value(3));
        mockMvc.perform(get("/api/jobs/{code}/runs", BlockingJob.JOB_CODE).param("limit", "2"))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].runId").value(runId));
    }

    @Test
    void cancel_stopsTheRun_andFreesTheJob() throws Exception {
        long runId = startBlocking();

        mockMvc.perform(post("/api/runs/{id}/cancel", runId))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/api/runs/" + runId));

        assertThat(waitForEnd(runId)).isEqualTo("CANCELLED");
        mockMvc.perform(get("/api/runs/{id}", runId))
                .andExpect(jsonPath("$.failureReason").value("Cancelled: Cancelled through the API"))
                .andExpect(jsonPath("$.tasks[0].status").value("CANCELLED"));
        mockMvc.perform(post("/api/runs/{id}/cancel", runId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Run " + runId + " cannot be cancelled: it has already ended CANCELLED"));
        assertThat(runs.runningRunId(jobRepository.findByCode(BlockingJob.JOB_CODE).orElseThrow().getId())).isEmpty();
        mockMvc.perform(post("/api/runs/{id}/cancel", 999_999)).andExpect(status().isNotFound());
    }

    @Test
    void theSweeper_cancelsRunsThatTakeTooLong() throws Exception {
        long runId = startBlocking();
        JobSystemProperties.RunSettings noTime = new JobSystemProperties.RunSettings(4, 100, Duration.ofHours(1), Duration.ZERO);
        JobSystemProperties strict = new JobSystemProperties(properties.environment(), properties.task(), properties.pool(),
                properties.definitions(), noTime, properties.retention(), properties.security(), properties.notification(),
                properties.scheduling());

        assertThat(new StaleRunSweeper(runs, activeRuns, abandonedRuns, scheduler, strict).sweep()).isEqualTo(1);

        assertThat(waitForEnd(runId)).isEqualTo("CANCELLED");
        mockMvc.perform(get("/api/runs/{id}", runId))
                .andExpect(jsonPath("$.failureReason").value("Cancelled: It ran longer than job-system.runs.max-duration (PT0S)"));
    }

    @Test
    void theSweeper_closesRunsLeftRunningByAStoppedApplication_andFreesTheirJobs() {
        Long jobId = jobRepository.findByCode("RetentionJob").orElseThrow().getId();
        JobInstance stuck = new JobInstance();
        stuck.setJobId(jobId);
        stuck.setStatus(RunStatus.RUNNING);
        stuck.setTriggerSource(RunTrigger.SCHEDULE);
        stuck.setStartTime(Instant.now());
        stuck = jobInstanceRepository.save(stuck);
        jdbc.update("UPDATE job SET running_instance_id = ? WHERE id = ?", stuck.getId(), jobId);

        assertThat(sweeper.sweep()).isEqualTo(1);

        JobInstance closed = jobInstanceRepository.findById(stuck.getId()).orElseThrow();
        assertThat(closed.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(closed.getFailureReason()).isEqualTo(AbandonedRuns.REASON);
        assertThat(closed.getEndTime()).isNotNull();
        assertThat(runs.runningRunId(jobId)).isEmpty();
        assertThat(sweeper.sweep()).isZero();
    }

    @Test
    void retention_deletesOldRuns_butKeepsWhatResumeAndWatermarksNeed() {
        Long jobId = jobRepository.findByCode("RetentionJob").orElseThrow().getId();
        Instant old = Instant.now().minus(200, ChronoUnit.DAYS);
        JobInstance failed = save(jobId, RunStatus.FAILED, old, false, null, null);
        jdbc.update("INSERT INTO job_task_instance (job_id, job_instance_id, status, attempts, records_read, records_loaded,"
                + " records_failed, pages) VALUES (?, ?, 'FAILED', 1, 0, 0, 0, 0)", jobId, failed.getId());
        jdbc.update("INSERT INTO job_write_log (job_instance_id, page_no, scope, stage, status, record_count, created_at)"
                + " VALUES (?, 1, 'RECORD', 'LOAD', 'FAILED', 1, CURRENT_TIMESTAMP)", failed.getId());
        JobInstance watermark = save(jobId, RunStatus.SUCCEEDED, old, false, "w1", null);
        JobInstance resumed = save(jobId, RunStatus.FAILED, old, false, null, failed.getId());
        JobInstance dryRun = save(jobId, RunStatus.SUCCEEDED, old, true, null, null);

        assertThat(retention.deleteOlderThan(Instant.now().minus(90, ChronoUnit.DAYS))).isEqualTo(1);

        assertThat(jobInstanceRepository.findById(failed.getId())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM job_task_instance WHERE job_instance_id = ?", Long.class,
                failed.getId())).isZero();
        assertThat(jobInstanceRepository.findById(watermark.getId())).isPresent();   // where the next run starts
        assertThat(jobInstanceRepository.findById(resumed.getId())).isPresent()     // latest real run
                .get().extracting(JobInstance::getResumedFromId).isNull();
        assertThat(jobInstanceRepository.findById(dryRun.getId())).isPresent();     // latest run
        assertThat(runs.lastWatermark(jobId)).contains("w1");
    }

    private JobInstance save(Long jobId, RunStatus status, Instant at, boolean dryRun, String watermark, Long resumedFrom) {
        JobInstance run = new JobInstance();
        run.setJobId(jobId);
        run.setStatus(status);
        run.setTriggerSource(RunTrigger.MANUAL);
        run.setStartTime(at);
        run.setEndTime(at);
        run.setDryRun(dryRun);
        run.setNewWatermark(watermark);
        run.setResumedFromId(resumedFrom);
        return jobInstanceRepository.save(run);
    }

    @Test
    void jobsApi_listsJobs_andShowsOne() throws Exception {
        mockMvc.perform(get("/api/jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.jobCode == 'BlockingJob')].enabled").value(true));
        mockMvc.perform(get("/api/jobs/{code}", "RetentionJob"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobCode").value("RetentionJob"))
                .andExpect(jsonPath("$.definition").doesNotExist());
        mockMvc.perform(get("/api/jobs/{code}/validate", "RetentionJob"))
                .andExpect(jsonPath("$.valid").value(true));
        mockMvc.perform(get("/api/jobs/{code}", "NoSuchJob")).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/runs/{id}/failures", 999_999)).andExpect(status().isNotFound());
    }

    @Test
    void runMetrics_areRecorded() throws Exception {
        long runId = startBlocking();
        BlockingJob.release.countDown();
        waitForEnd(runId);

        mockMvc.perform(get("/actuator/metrics/job.runs").param("tag", "job:BlockingJob"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.measurements[0].value").isNumber());
        mockMvc.perform(get("/actuator/metrics/job.runs.active")).andExpect(status().isOk());
    }
}
