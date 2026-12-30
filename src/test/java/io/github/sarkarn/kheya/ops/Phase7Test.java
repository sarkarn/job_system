package io.github.sarkarn.kheya.ops;

import com.jayway.jsonpath.JsonPath;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.JobTaskResult;
import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunListener;
import io.github.sarkarn.kheya.core.RunOrigin;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.TaskFactory;
import io.github.sarkarn.kheya.runlog.RunLogWriter;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Phase 7: run parameters, job groups, pausing, progress and run logs, through the API. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "kheya.definitions.location=classpath:phase7-definitions/")
class Phase7Test {

    /** Reports half-way progress, logs a line, then waits for a permit. */
    @Slf4j
    static class BlockingJob implements TaskFactory {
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
                    progress(0.5, "half way");
                    log.info("working on part {}", 1);
                    started.add(run.jobInstanceId());
                    permits.acquire();
                    return new JobTaskResult();
                }
            });
        }
    }

    /** Records the parameters its runs were given. */
    static class ParamJob implements TaskFactory {
        static final BlockingQueue<Map<String, Object>> seen = new LinkedBlockingQueue<>();

        @Override
        public List<Task> createTasks() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Task> createTasks(RunContext run) {
            return List.of(new Task(null) {
                @Override
                public JobTaskResult execute() {
                    seen.add(run.parameters());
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
                    return new JobTaskResult();
                }
            });
        }
    }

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
        BlockingJob blockingJob() {
            return new BlockingJob();
        }

        @Bean
        ParamJob paramJob() {
            return new ParamJob();
        }

        @Bean
        QuickJob quickJob() {
            return new QuickJob();
        }

        @Bean
        LaunchFailures phase7LaunchFailures() {
            return new LaunchFailures();
        }
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JobRunner runner;
    @Autowired
    RunLogWriter runLog;
    @Autowired
    LaunchFailures launchFailures;
    @Autowired
    io.github.sarkarn.kheya.service.JobInstanceService runs;
    @Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbc;

    @AfterEach
    void releaseEverything() throws Exception {
        BlockingJob.permits.release(100);
        mockMvc.perform(post("/api/v1/scheduler/resume"));
    }

    private ResultActions start(String jobName, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/jobs/{jobName}/runs", jobName).contentType(MediaType.APPLICATION_JSON)
                .content(body == null ? "" : body));
    }

    private long started(ResultActions result) throws Exception {
        return ((Number) JsonPath.read(result.andExpect(status().isAccepted()).andReturn().getResponse()
                .getContentAsString(), "$.runId")).longValue();
    }

    private String body(long runId) throws Exception {
        return mockMvc.perform(get("/api/v1/runs/{id}", runId)).andReturn().getResponse().getContentAsString();
    }

    private String waitForEnd(long runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            String status = JsonPath.read(body(runId), "$.status");
            if (!"RUNNING".equals(status) && !"QUEUED".equals(status)) {
                return status;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("run " + runId + " did not end");
    }

    @Test
    void parameters_areChecked_storedOnTheRun_andGivenToTheJob() throws Exception {
        ParamJob.seen.clear();
        start("ParamJob", "{\"parameters\": {\"region\": \"APAC\", \"asOf\": \"2026-01-31\"}}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Parameter region must be one of [EU, US]"));
        start("ParamJob", "{\"parameters\": {\"region\": \"US\"}}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Parameter 'asOf' is required"));

        long run = started(start("ParamJob", "{\"parameters\": {\"asOf\": \"2026-01-31\"}}"));

        assertThat(ParamJob.seen.poll(10, TimeUnit.SECONDS)).isEqualTo(Map.of("region", "EU", "asOf", "2026-01-31"));
        assertThat(waitForEnd(run)).isEqualTo("SUCCEEDED");
        mockMvc.perform(get("/api/v1/runs/{id}", run))
                .andExpect(jsonPath("$.parameters.region").value("EU"))
                .andExpect(jsonPath("$.parameters.asOf").value("2026-01-31"))
                .andExpect(jsonPath("$.startedBy").value("key-1"));
    }

    @Test
    void aChain_passesParametersOn() throws Exception {
        ParamJob.seen.clear();
        long upstream = started(start("Upstream", "{\"parameters\": {\"region\": \"US\"}}"));

        assertThat(ParamJob.seen.poll(10, TimeUnit.SECONDS)).isEqualTo(Map.of("region", "US", "asOf", "2026-01-31"));
        assertThat(waitForEnd(upstream)).isEqualTo("SUCCEEDED");
        List<Integer> chained = JsonPath.read(body(upstream), "$.triggeredRuns");
        mockMvc.perform(get("/api/v1/runs/{id}", chained.getFirst()))
                .andExpect(jsonPath("$.trigger").value("CHAIN"))
                .andExpect(jsonPath("$.startedBy").value("run " + upstream))
                .andExpect(jsonPath("$.parameters.region").value("US"));
    }

    @Test
    void aGroup_runsAtMostMaxConcurrentJobs_andHandsItsPlaceToAQueuedRun() throws Exception {
        BlockingJob.permits.drainPermits();
        BlockingJob.started.clear();
        long first = started(start("FinanceA", null));
        assertThat(BlockingJob.started.poll(10, TimeUnit.SECONDS)).isEqualTo(first);

        start("FinanceC", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Job 'FinanceC' cannot start: its group 'finance' already runs 1"
                        + " job(s) (maxConcurrent 1)"));
        long queued = ((Number) JsonPath.read(start("FinanceB", null).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("QUEUED")).andReturn().getResponse().getContentAsString(),
                "$.runId")).longValue();

        BlockingJob.permits.release();
        assertThat(waitForEnd(first)).isEqualTo("SUCCEEDED");
        assertThat(waitForEnd(queued)).isEqualTo("SUCCEEDED");

        mockMvc.perform(get("/api/v1/jobs").param("group", "finance"))
                .andExpect(jsonPath("$[*].jobName").value(org.hamcrest.Matchers.contains("FinanceA", "FinanceB", "FinanceC")))
                .andExpect(jsonPath("$[0].group").value("finance"));
    }

    @Test
    void aRemovedGroupLimit_letsARunQueuedForTheGroupStart() throws Exception {
        BlockingJob.permits.drainPermits();
        BlockingJob.started.clear();
        long first = started(start("FinanceA", null));
        assertThat(BlockingJob.started.poll(10, TimeUnit.SECONDS)).isEqualTo(first);
        long queued = ((Number) JsonPath.read(start("FinanceB", null).andExpect(jsonPath("$.status").value("QUEUED"))
                .andReturn().getResponse().getContentAsString(), "$.runId")).longValue();

        assertThat(runs.fillGroupPlaces(Map.of("finance", 1))).isEmpty(); // still full
        // maxConcurrent taken out of groups.json: the group's row goes, and FinanceB, whose job is free, gets it.
        assertThat(runs.fillGroupPlaces(Map.of())).containsExactly(queued);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_group_lock WHERE group_name = 'finance'",
                Integer.class)).isZero();
        runner.startQueued(queued);

        BlockingJob.permits.release(2);
        assertThat(waitForEnd(first)).isEqualTo("SUCCEEDED");
        assertThat(waitForEnd(queued)).isEqualTo("SUCCEEDED");
    }

    @Test
    void aDisabledGroup_switchesOffItsJobs() throws Exception {
        start("OffJob", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Job 'OffJob' is not active: its group 'off' is switched off"));
        mockMvc.perform(get("/api/v1/jobs/OffJob")).andExpect(jsonPath("$.enabled").value(false));
    }

    @Test
    void aPausedJob_startsOnlyThroughTheApi() throws Exception {
        launchFailures.failures.clear();
        mockMvc.perform(post("/api/v1/jobs/Pausable/pause").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"maintenance\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paused").value(true))
                .andExpect(jsonPath("$.pause.pausedBy").value("key-1"))
                .andExpect(jsonPath("$.pause.reason").value("maintenance"));
        mockMvc.perform(get("/api/v1/jobs")).andExpect(jsonPath("$[?(@.jobName == 'Pausable')].paused.reason")
                .value(org.hamcrest.Matchers.contains("maintenance")));

        assertThat(runner.startAutomatically("Pausable", RunTrigger.SCHEDULE, RunOrigin.slot(Instant.now()), false))
                .isEmpty();
        assertThat(waitForEnd(started(start("ChainToPausable", null)))).isEqualTo("SUCCEEDED");
        assertThat(launchFailures.failures).containsExactly(
                "Pausable CHAIN: Not started: job 'Pausable' is paused (by key-1: maintenance)");
        assertThat(waitForEnd(started(start("Pausable", null)))).isEqualTo("SUCCEEDED");

        mockMvc.perform(post("/api/v1/jobs/Pausable/resume")).andExpect(jsonPath("$.paused").value(false));
        mockMvc.perform(post("/api/v1/scheduler/pause")).andExpect(jsonPath("$.paused").value(true));
        mockMvc.perform(get("/api/v1/jobs/Pausable")).andExpect(jsonPath("$.paused.jobName").doesNotExist())
                .andExpect(jsonPath("$.paused.pausedBy").value("key-1"));
        assertThat(runner.startAutomatically("Pausable", RunTrigger.SCHEDULE, RunOrigin.slot(Instant.now()), false))
                .isEmpty();
        mockMvc.perform(post("/api/v1/scheduler/resume")).andExpect(jsonPath("$.paused").value(false));
        mockMvc.perform(get("/api/v1/audit").param("jobName", "Pausable"))
                .andExpect(jsonPath("$[?(@.action == 'POST /api/v1/jobs/{jobName}/pause')].details")
                        .value(org.hamcrest.Matchers.contains("reason: maintenance")));
    }

    @Test
    void aRunShowsItsProgress_andKeepsItsLogLines() throws Exception {
        BlockingJob.permits.drainPermits();
        BlockingJob.started.clear();
        long run = started(start("Worker", null));
        assertThat(BlockingJob.started.poll(10, TimeUnit.SECONDS)).isEqualTo(run);

        mockMvc.perform(get("/api/v1/runs/{id}", run))
                .andExpect(jsonPath("$.progress").value(0.5))
                .andExpect(jsonPath("$.tasks[0].progressMessage").value("half way"));

        BlockingJob.permits.release();
        assertThat(waitForEnd(run)).isEqualTo("SUCCEEDED");
        assertThat(runLog.flush(Duration.ofSeconds(10))).isTrue();

        String log = mockMvc.perform(get("/api/v1/runs/{id}/log", run)).andExpect(status().isOk())
                .andExpect(jsonPath("$.finished").value(true))
                .andExpect(jsonPath("$.lines[?(@.message == 'working on part 1')].level")
                        .value(org.hamcrest.Matchers.contains("INFO")))
                .andReturn().getResponse().getContentAsString();
        int next = JsonPath.read(log, "$.next");
        List<Integer> seqs = JsonPath.read(log, "$.lines[*].seq");
        assertThat(seqs).isNotEmpty().startsWith(1).isSorted();
        assertThat(next).isEqualTo(seqs.getLast());
        mockMvc.perform(get("/api/v1/runs/{id}/log", run).param("after", String.valueOf(next)))
                .andExpect(jsonPath("$.lines").isEmpty())
                .andExpect(jsonPath("$.next").value(next));
        mockMvc.perform(get("/api/v1/runs/{id}", run)).andExpect(jsonPath("$.progress").value(1.0));
        mockMvc.perform(get("/api/v1/runs/{id}/log", run)).andExpect(jsonPath("$.lines[*].message",
                org.hamcrest.Matchers.hasItem(containsString("SUCCEEDED"))));
    }
}
