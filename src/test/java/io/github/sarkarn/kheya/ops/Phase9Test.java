package io.github.sarkarn.kheya.ops;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.JobTaskResult;
import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.TaskFactory;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Phase 9: HTTP call jobs, idempotent starts, waiting for a run, run outputs, alert thresholds. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "kheya.definitions.location=classpath:phase9-definitions/")
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Phase9Test {

    /** A request the fake billing API received. */
    record Received(String method, String path, String auth, String body) {
    }

    static final HttpServer API;
    static final BlockingQueue<Received> calls = new LinkedBlockingQueue<>();
    static final BlockingQueue<String> webhookEvents = new LinkedBlockingQueue<>();

    static {
        try {
            API = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        API.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getRawPath();
            int status;
            byte[] answer;
            if (path.equals("/hook")) {
                webhookEvents.add(JsonPath.read(body, "$.event"));
                status = 204;
                answer = new byte[0];
            } else if (path.equals("/broken")) {
                calls.add(new Received(exchange.getRequestMethod(), path, exchange.getRequestHeaders().getFirst("Authorization"), body));
                status = 500;
                answer = "{\"error\": \"leak-me: the account number is 12345\"}".getBytes(StandardCharsets.UTF_8);
            } else {
                calls.add(new Received(exchange.getRequestMethod(), path, exchange.getRequestHeaders().getFirst("Authorization"), body));
                status = 202;
                answer = "{\"accepted\": true}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(status, answer.length == 0 ? -1 : answer.length);
            if (answer.length > 0) {
                exchange.getResponseBody().write(answer);
            }
            exchange.close();
        });
        API.start();
    }

    @DynamicPropertySource
    static void api(DynamicPropertyRegistry registry) {
        registry.add("phase9.api-url", () -> "http://127.0.0.1:" + API.getAddress().getPort());
        registry.add("secret.billing-token", () -> "b1ll1ng");
    }

    @AfterAll
    static void stopApi() {
        API.stop(0);
    }

    /** Outputs a row count. */
    static class CounterJob implements TaskFactory {
        @Override
        public List<Task> createTasks() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Task> createTasks(RunContext run) {
            return List.of(new Task(null) {
                @Override
                public JobTaskResult execute() {
                    output("rowCount", 42);
                    run.output("asOf", "2026-12-29");
                    return new JobTaskResult();
                }
            });
        }
    }

    /** Records the parameters its runs were given. */
    static class ReceiverJob implements TaskFactory {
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

    /** Fails while {@link #failing} is set. */
    static class FlakyJob implements TaskFactory {
        static final AtomicBoolean failing = new AtomicBoolean(true);

        @Override
        public List<Task> createTasks() {
            return List.of(new Task(null) {
                @Override
                public JobTaskResult execute() {
                    if (failing.get()) {
                        throw new io.github.sarkarn.kheya.core.error.NonRetryableException("flaky");
                    }
                    return new JobTaskResult();
                }
            });
        }
    }

    /** Waits for a permit. */
    static class WaiterJob implements TaskFactory {
        static final Semaphore permits = new Semaphore(0);

        @Override
        public List<Task> createTasks() {
            return List.of(new Task(null) {
                @Override
                public JobTaskResult execute() throws InterruptedException {
                    permits.acquire();
                    return new JobTaskResult();
                }
            });
        }
    }

    @TestConfiguration
    static class Jobs {
        @Bean
        CounterJob counterJob() {
            return new CounterJob();
        }

        @Bean
        ReceiverJob receiverJob() {
            return new ReceiverJob();
        }

        @Bean
        FlakyJob flakyJob() {
            return new FlakyJob();
        }

        @Bean
        WaiterJob waiterJob() {
            return new WaiterJob();
        }
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JobRunner runner;
    @Autowired
    io.github.sarkarn.kheya.service.JobInstanceService runs;

    @AfterEach
    void releaseEverything() {
        WaiterJob.permits.release(100);
    }

    private ResultActions start(String jobName, String key, String body) throws Exception {
        var request = post("/api/v1/jobs/{jobName}/runs", jobName).contentType(MediaType.APPLICATION_JSON)
                .content(body == null ? "" : body);
        return mockMvc.perform(key == null ? request : request.header("Idempotency-Key", key));
    }

    private static long runId(ResultActions result) throws Exception {
        return ((Number) JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.runId")).longValue();
    }

    private String finished(long runId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            String body = mockMvc.perform(get("/api/v1/runs/{id}", runId)).andReturn().getResponse().getContentAsString();
            String status = JsonPath.read(body, "$.status");
            if (!"RUNNING".equals(status) && !"QUEUED".equals(status)) {
                return body;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("run " + runId + " did not end");
    }

    @Test
    void anHttpCallJob_postsToItsPath_withEncodedParameters_andRecordsTheStatus() throws Exception {
        calls.clear();
        long run = runId(start("CloseDay", null, "{\"parameters\": {\"asOf\": \"2026-12-29 a/b\"}}")
                .andExpect(status().isAccepted()));

        String body = finished(run);

        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("SUCCEEDED");
        assertThat((Integer) JsonPath.read(body, "$.outputs.statusCode")).isEqualTo(202);
        assertThat((Object) JsonPath.read(body, "$.outputs.durationMs")).isNotNull();
        Received received = calls.poll(5, TimeUnit.SECONDS);
        assertThat(received.method()).isEqualTo("POST");
        assertThat(received.path()).as("the value is one encoded path segment").isEqualTo("/days/2026-12-29%20a%2Fb/close");
        assertThat(received.auth()).isEqualTo("Bearer b1ll1ng");
        assertThat(received.body()).contains("\"asOf\":\"2026-12-29 a/b\"").contains("\"final\":true");
        mockMvc.perform(get("/api/v1/jobs/CloseDay")).andExpect(jsonPath("$.jobType").value("HTTP_CALL"))
                .andExpect(jsonPath("$.definition.performance.maxAttempts").value(4))
                .andExpect(jsonPath("$.definition.performance.pageSize").doesNotExist());
    }

    @Test
    void anUnexpectedStatus_failsTheRun_withoutQuotingTheResponse() throws Exception {
        long run = runId(start("BrokenCall", null, null).andExpect(status().isAccepted()));

        String body = finished(run);

        assertThat((String) JsonPath.read(body, "$.status")).isEqualTo("FAILED");
        assertThat((String) JsonPath.read(body, "$.failureReason")).contains("GET /broken returned HTTP 500")
                .doesNotContain("leak-me").doesNotContain("12345");
        assertThat((Integer) JsonPath.read(body, "$.outputs.statusCode")).isEqualTo(500);
    }

    @Test
    void aRepeatedIdempotencyKey_returnsTheSameRun_andOtherParametersAre422() throws Exception {
        long first = runId(start("Idempotent", "order-77", "{\"parameters\": {\"rows\": 5}}")
                .andExpect(status().isAccepted()));
        finished(first);

        long again = runId(start("Idempotent", "order-77", "{\"parameters\": {\"rows\": 5}}")
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Location", "/api/v1/runs/" + first)));
        assertThat(again).isEqualTo(first);

        start("Idempotent", "order-77", "{\"parameters\": {\"rows\": 6}}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value(containsString("run " + first)));
        start("Idempotent", "has space", null).andExpect(status().isBadRequest());

        long otherKey = runId(start("Idempotent", "order-78", "{\"parameters\": {\"rows\": 5}}")
                .andExpect(status().isAccepted()));
        assertThat(otherKey).isNotEqualTo(first);
        finished(otherKey);
    }

    @Test
    void waitFor_answersWhenTheRunEnds_orWhenTheWaitIsOver() throws Exception {
        WaiterJob.permits.drainPermits();
        long run = runId(start("Waiter", null, null).andExpect(status().isAccepted()));

        MvcResult shortWait = mockMvc.perform(get("/api/v1/runs/{id}", run).param("waitFor", "PT1S"))
                .andExpect(request().asyncStarted()).andReturn();
        mockMvc.perform(asyncDispatch(shortWait)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RUNNING"));

        MvcResult waiting = mockMvc.perform(get("/api/v1/runs/{id}", run).param("waitFor", "PT30S"))
                .andExpect(request().asyncStarted()).andReturn();
        WaiterJob.permits.release();
        mockMvc.perform(asyncDispatch(waiting)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        mockMvc.perform(get("/api/v1/runs/{id}", run).param("waitFor", "PT2M")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/runs/{id}", run).param("waitFor", "soon")).andExpect(status().isBadRequest());
    }

    @Test
    void outputs_areShownWithTheRun_andPassedOnByChains() throws Exception {
        ReceiverJob.seen.clear();
        long run = runId(start("Counter", null, null).andExpect(status().isAccepted()));

        String body = finished(run);

        assertThat((Map<String, Object>) JsonPath.read(body, "$.outputs"))
                .isEqualTo(Map.of("rowCount", 42, "asOf", "2026-12-29"));
        assertThat(ReceiverJob.seen.poll(10, TimeUnit.SECONDS)).isEqualTo(Map.of("rows", 42L, "label", "rows=42"));
        // What fixed-delay schedules count from, read from the database.
        assertThat(runs.lastEndTime("Counter")).contains(java.time.Instant.parse(JsonPath.read(body, "$.endTime")));
    }

    @Test
    void alertAfterThree_quietForSixHours_thenRecovered() throws Exception {
        webhookEvents.clear();
        FlakyJob.failing.set(true);
        List<RunStatus> ends = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            JobInstance run = runner.run("Flaky", RunTrigger.API);
            ends.add(run.getStatus());
        }
        FlakyJob.failing.set(false);
        ends.add(runner.run("Flaky", RunTrigger.API).getStatus());

        assertThat(ends).containsExactly(RunStatus.FAILED, RunStatus.FAILED, RunStatus.FAILED, RunStatus.FAILED,
                RunStatus.SUCCEEDED);
        // The first two failures send nothing, the third alerts, the fourth is in the quiet time,
        // and the success after the alert sends RECOVERED.
        assertThat(webhookEvents.poll(10, TimeUnit.SECONDS)).isEqualTo("FAILED");
        assertThat(webhookEvents.poll(10, TimeUnit.SECONDS)).isEqualTo("RECOVERED");
        assertThat(webhookEvents.poll(1, TimeUnit.SECONDS)).isNull();

        // A later success sends nothing more.
        runner.run("Flaky", RunTrigger.API);
        assertThat(webhookEvents.poll(1, TimeUnit.SECONDS)).isNull();
    }
}
