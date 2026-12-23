package com.nns.job.system;

import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobTaskResult;
import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.Task;
import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.db.repository.JobInstanceRepository;
import com.nns.job.system.db.repository.JobRepository;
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
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JobSystemApplicationTests {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JobRepository jobRepository;
    @Autowired
    JobInstanceRepository jobInstanceRepository;
    @Autowired
    JobTaskInstanceRepository jobTaskInstanceRepository;

    @Test
    void jobsDefinedInCode_areRegisteredAtStartup() {
        JobEntity testJob = jobRepository.findByCode(TestJobFactory.JOB_CODE).orElseThrow();
        assertThat(testJob.getName()).isEqualTo("Test Job");
        assertThat(testJob.active()).isTrue();
        assertThat(testJob.getJobGroupId()).isNotNull();
        assertThat(jobRepository.findByCode(FailingJobFactory.JOB_CODE)).isPresent();
    }

    @Test
    void testJob_runsAllTasks_andRecordsTheRun() throws Exception {
        String body = ApiRuns.finished(mockMvc, post("/api/jobs/{code}/runs", TestJobFactory.JOB_CODE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.jobCode").value(TestJobFactory.JOB_CODE))
                .andReturn().getResponse().getContentAsString();

        long runId = ((Number) JsonPath.read(body, "$.runId")).longValue();
        Long jobId = jobRepository.findByCode(TestJobFactory.JOB_CODE).orElseThrow().getId();

        JobInstance instance = jobInstanceRepository.findById(runId).orElseThrow();
        assertThat(instance.getJobId()).isEqualTo(jobId);
        assertThat(instance.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(instance.getEndTime()).isAfterOrEqualTo(instance.getStartTime());
        assertThat(instance.getTriggerSource()).isEqualTo(RunTrigger.API);
        assertThat(instance.getEnvironment()).isEqualTo("test");

        List<JobTaskInstance> tasks = jobTaskInstanceRepository.findByJobInstanceId(runId);
        assertThat(tasks).hasSize(10).allSatisfy(task -> {
            assertThat(task.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(task.getJobId()).isEqualTo(jobId);
            assertThat(task.getAttempts()).isEqualTo(1);
        });
    }

    @Test
    void failingJob_isRecordedAsFailed_withItsReason() throws Exception {
        String body = ApiRuns.finished(mockMvc, post("/api/jobs/{code}/runs", FailingJobFactory.JOB_CODE))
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
        String body = ApiRuns.finished(mockMvc, post("/api/jobs/{code}/runs", PartialJobFactory.JOB_CODE))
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
    void inactiveJob_returns409_andDoesNotRun() throws Exception {
        JobEntity job = jobRepository.findByCode(InactiveJobFactory.JOB_CODE).orElseThrow();
        job.setIsActive("N");
        jobRepository.save(job);
        long runsBefore = jobInstanceRepository.count();

        mockMvc.perform(post("/api/jobs/{code}/runs", InactiveJobFactory.JOB_CODE))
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
    static class PartialJobFactory implements JobFactory {
        static final String JOB_CODE = "PartialJob";

        @Override
        public String jobCode() {
            return JOB_CODE;
        }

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
    static class FailingJobFactory implements JobFactory {
        static final String JOB_CODE = "FailingJob";

        @Override
        public String jobCode() {
            return JOB_CODE;
        }

        @Override
        public List<Task> createTasks() {
            return List.of(task(false), task(true));
        }
    }

    static class InactiveJobFactory implements JobFactory {
        static final String JOB_CODE = "InactiveJob";

        @Override
        public String jobCode() {
            return JOB_CODE;
        }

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
