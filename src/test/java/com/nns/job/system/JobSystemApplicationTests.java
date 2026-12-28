package com.nns.job.system;

import com.nns.job.system.core.TaskFactory;
import com.nns.job.system.core.JobTaskResult;
import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.Task;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.db.repository.JobInstanceRepository;
import com.nns.job.system.db.repository.JobTaskInstanceRepository;
import com.nns.job.system.exec.TestJobFactory;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "job-system.definitions.location=classpath:app-test-definitions/")
class JobSystemApplicationTests {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JobInstanceRepository jobInstanceRepository;
    @Autowired
    JobTaskInstanceRepository jobTaskInstanceRepository;

    @Test
    void javaJobs_takeTheirSettingsFromTheirDefinitionFiles() throws Exception {
        mockMvc.perform(get("/api/jobs/{code}", TestJobFactory.JOB_NAME))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("JAVA"))
                .andExpect(jsonPath("$.description").value("Sample Java job: ten tasks that each log a line"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.definition.factory").value("testJobFactory"));
        mockMvc.perform(get("/api/jobs/{code}", InactiveJobFactory.JOB_NAME))
                .andExpect(jsonPath("$.enabled").value(false));
        mockMvc.perform(get("/api/jobs")).andExpect(jsonPath("$[*].jobName").value(
                org.hamcrest.Matchers.containsInAnyOrder("FailingJob", "InactiveJob", "PartialJob", "TestJob")));
    }

    @Test
    void testJob_runsAllTasks_andRecordsTheRun() throws Exception {
        String body = ApiRuns.finished(mockMvc, post("/api/jobs/{code}/runs", TestJobFactory.JOB_NAME))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.jobName").value(TestJobFactory.JOB_NAME))
                .andReturn().getResponse().getContentAsString();

        long runId = ((Number) JsonPath.read(body, "$.runId")).longValue();
        JobInstance instance = jobInstanceRepository.findById(runId).orElseThrow();
        assertThat(instance.getJobName()).isEqualTo(TestJobFactory.JOB_NAME);
        assertThat(instance.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(instance.getEndTime()).isAfterOrEqualTo(instance.getStartTime());
        assertThat(instance.getTriggerSource()).isEqualTo(RunTrigger.API);
        assertThat(instance.getEnvironment()).isEqualTo("test");

        List<JobTaskInstance> tasks = jobTaskInstanceRepository.findByJobInstanceId(runId);
        assertThat(tasks).hasSize(10).allSatisfy(task -> {
            assertThat(task.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(task.getAttempts()).isEqualTo(1);
        });
    }

    @Test
    void failingJob_isRecordedAsFailed_withItsReason() throws Exception {
        String body = ApiRuns.finished(mockMvc, post("/api/jobs/{code}/runs", FailingJobFactory.JOB_NAME))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andReturn().getResponse().getContentAsString();

        long runId = ((Number) JsonPath.read(body, "$.runId")).longValue();
        JobInstance instance = jobInstanceRepository.findById(runId).orElseThrow();
        assertThat(instance.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(instance.getFailureReason()).startsWith("1 of 2 tasks failed").contains("source unavailable");

        assertThat(instance.getErrorClass()).isEqualTo(IllegalStateException.class.getName());

        assertThat(jobTaskInstanceRepository.findByJobInstanceId(runId))
                .extracting(JobTaskInstance::getStatus)
                .containsExactlyInAnyOrder(RunStatus.SUCCEEDED, RunStatus.FAILED);
        JobTaskInstance failed = jobTaskInstanceRepository.findByJobInstanceId(runId).stream()
                .filter(task -> task.getStatus() == RunStatus.FAILED).findFirst().orElseThrow();
        assertThat(failed.getAttempts()).isEqualTo(3); // unclassified errors are retried by default
    }

    @Test
    void jobWithFailedRecords_endsPartial_withCountersStored() throws Exception {
        String body = ApiRuns.finished(mockMvc, post("/api/jobs/{code}/runs", PartialJobFactory.JOB_NAME))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PARTIAL"))
                .andExpect(jsonPath("$.recordsRead").value(20))
                .andExpect(jsonPath("$.recordsLoaded").value(19))
                .andExpect(jsonPath("$.recordsFailed").value(1))
                .andExpect(jsonPath("$.trigger").value("API"))
                .andReturn().getResponse().getContentAsString();

        long runId = ((Number) JsonPath.read(body, "$.runId")).longValue();
        JobInstance instance = jobInstanceRepository.findById(runId).orElseThrow();
        assertThat(instance.getStatus()).isEqualTo(RunStatus.PARTIAL);
        assertThat(instance.getRecordsFailed()).isEqualTo(1);
        assertThat(instance.getFailureReason()).isEqualTo("1 record failed");
    }

    @Test
    void unknownJob_returns404() throws Exception {
        mockMvc.perform(post("/api/jobs/{code}/runs", "NoSuchJob"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Job 'NoSuchJob' not found"));
    }

    @Test
    void disabledJob_returns409_andDoesNotRun() throws Exception {
        long runsBefore = jobInstanceRepository.count();

        mockMvc.perform(post("/api/jobs/{code}/runs", InactiveJobFactory.JOB_NAME))
                .andExpect(status().isConflict());

        assertThat(jobInstanceRepository.count()).isEqualTo(runsBefore);
    }

    @TestConfiguration
    static class TestJobs {

        @Bean
        FailingJobFactory failingJobFactory() {
            return new FailingJobFactory();
        }

        @Bean
        InactiveJobFactory inactiveJobFactory() {
            return new InactiveJobFactory();
        }

        @Bean
        PartialJobFactory partialJobFactory() {
            return new PartialJobFactory();
        }
    }

    /** Two tasks of ten records each; one record fails. */
    static class PartialJobFactory implements TaskFactory {
        static final String JOB_NAME = "PartialJob";

        @Override
        public List<Task> createTasks() {
            return List.of(result(JobTaskResult.records(10, 10, 0)), result(JobTaskResult.records(10, 9, 1)));
        }
    }

    private static Task result(JobTaskResult result) {
        return new Task(null) {
            @Override
            public JobTaskResult execute() {
                return result;
            }
        };
    }

    /** Two tasks: one succeeds, one always fails. */
    static class FailingJobFactory implements TaskFactory {
        static final String JOB_NAME = "FailingJob";

        @Override
        public List<Task> createTasks() {
            return List.of(task(false), task(true));
        }
    }

    static class InactiveJobFactory implements TaskFactory {
        static final String JOB_NAME = "InactiveJob";

        @Override
        public List<Task> createTasks() {
            return List.of(task(false));
        }
    }

    private static Task task(boolean fail) {
        return new Task(null) {
            @Override
            public JobTaskResult execute() {
                if (fail) {
                    throw new IllegalStateException("source unavailable");
                }
                return new JobTaskResult();
            }
        };
    }
}
