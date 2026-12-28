package com.nns.job.system.pipeline;

import com.nns.job.system.ApiRuns;
import com.jayway.jsonpath.JsonPath;
import com.nns.job.system.connector.LoadResult;
import com.nns.job.system.connector.Page;
import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.error.NonRetryableException;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.repository.JobInstanceRepository;
import com.nns.job.system.db.repository.JobRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.mail.BodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 3 end to end: Postgres to Postgres jobs from src/test/resources/e2e3-definitions, each
 * with its own source and destination tables, run through the API.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class DataCorrectnessEndToEndTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("job-system.definitions.location", () -> "classpath:e2e3-definitions/");
        registry.add("e2e.pg.url", POSTGRES::getJdbcUrl);
        registry.add("e2e.pg.user", POSTGRES::getUsername);
        registry.add("secret.pg-password", POSTGRES::getPassword);
    }

    /** Crashes the run on its third page read, once; counts how often each row is written. */
    static class CrashOnce extends GenericHandler {
        final AtomicInteger extracts = new AtomicInteger();
        final AtomicBoolean crashed = new AtomicBoolean();
        final Map<Object, AtomicInteger> writes = new ConcurrentHashMap<>();

        @Override
        public Page extract(PipelineContext context, Object cursor) throws Exception {
            if (extracts.incrementAndGet() == 3 && crashed.compareAndSet(false, true)) {
                throw new NonRetryableException("simulated crash");
            }
            return super.extract(context, cursor);
        }

        @Override
        public LoadResult load(PipelineContext context, List<Map<String, Object>> rows) throws Exception {
            rows.forEach(row -> writes.computeIfAbsent(row.get("id"), id -> new AtomicInteger()).incrementAndGet());
            return super.load(context, rows);
        }
    }

    /** Keeps sent emails instead of sending them. */
    static class CapturingMailSender extends JavaMailSenderImpl {
        final List<MimeMessage> sent = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
            sent.addAll(List.of(mimeMessages));
        }
    }

    @TestConfiguration
    static class Handlers {
        @Bean
        CrashOnce crashOnce() {
            return new CrashOnce();
        }

        @Bean
        CapturingMailSender mailSender() {
            return new CapturingMailSender();
        }
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate appDb;
    @Autowired
    JobRepository jobRepository;
    @Autowired
    JobInstanceRepository jobInstanceRepository;
    @Autowired
    CrashOnce crashOnce;
    @Autowired
    CapturingMailSender mailSender;

    @BeforeAll
    static void tables() throws Exception {
        sql("CREATE SCHEMA crm", "CREATE SCHEMA dw");
        for (String name : List.of("contacts_a", "contacts_dirty", "contacts_r", "contacts_d", "contacts_x", "contacts_rp")) {
            sql("CREATE TABLE crm." + name + " (id BIGINT PRIMARY KEY, email TEXT, updated_at TIMESTAMPTZ)",
                    "INSERT INTO crm." + name + " SELECT n, 'user' || n || '@example.com',"
                            + " TIMESTAMPTZ '2026-01-01T00:00:00Z' + n * INTERVAL '1 minute' FROM generate_series(1, 500) n");
        }
        sql("UPDATE crm.contacts_dirty SET email = 'not-an-email' WHERE id = 250");
        sql("UPDATE crm.contacts_rp SET email = 'not-an-email' WHERE id = 250");
        for (String name : List.of("contacts_a", "contacts_checked", "contacts_resumed", "contacts_dry", "contacts_abandoned", "contacts_replay")) {
            sql("CREATE TABLE dw." + name + " (id BIGINT PRIMARY KEY, email TEXT CHECK (email LIKE '%@%'),"
                    + " updated_at TIMESTAMPTZ)");
        }
    }

    private static void sql(String... statements) throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement()) {
            for (String statement : statements) {
                s.execute(statement);
            }
        }
    }

    private static long count(String table) throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private ResultActions run(String jobCode, String body) throws Exception {
        var request = post("/api/jobs/{code}/runs", jobCode);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return ApiRuns.finished(mockMvc, request);
    }

    /** Emails with this subject; other tests run this job too. */
    private List<MimeMessage> mailsAbout(String subject) {
        return mailSender.sent.stream().filter(mail -> {
            try {
                return subject.equals(mail.getSubject());
            } catch (jakarta.mail.MessagingException ex) {
                throw new IllegalStateException(ex);
            }
        }).toList();
    }

    private static long runId(ResultActions result) throws Exception {
        return ((Number) JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.runId")).longValue();
    }

    @Test
    void aSecondRunWithNoSourceChanges_readsNothing_andANewRowIsPickedUp() throws Exception {
        run("e3_incremental", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.recordsRead").value(500))
                .andExpect(jsonPath("$.newWatermark").value("2026-01-01T08:20:00Z"));

        run("e3_incremental", null)
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.recordsRead").value(0))
                .andExpect(jsonPath("$.newWatermark").value("2026-01-01T08:20:00Z"));
        assertThat(count("dw.contacts_a")).isEqualTo(500);

        sql("INSERT INTO crm.contacts_a VALUES (501, 'new@example.com', '2026-02-01T00:00:00Z')");
        run("e3_incremental", null)
                .andExpect(jsonPath("$.recordsRead").value(1))
                .andExpect(jsonPath("$.newWatermark").value("2026-02-01T00:00:00Z"));
        assertThat(count("dw.contacts_a")).isEqualTo(501);
    }

    @Test
    void oneBadRowInABatchOf500_loads499_logsTheBadOne_andHoldsTheWatermark() throws Exception {
        long runId = runId(run("e3_dirty", null)
                .andExpect(jsonPath("$.status").value("PARTIAL"))
                .andExpect(jsonPath("$.recordsLoaded").value(499))
                .andExpect(jsonPath("$.recordsFailed").value(1))
                .andExpect(jsonPath("$.newWatermark").value("2000-01-01T00:00:00Z")));

        assertThat(count("dw.contacts_checked")).isEqualTo(499);
        List<Map<String, Object>> failures = appDb.queryForList(
                "SELECT stage, scope, record_key, error_message FROM job_write_log WHERE job_instance_id = ? AND status = 'FAILED'",
                runId);
        assertThat(failures).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("stage", "LOAD").containsEntry("scope", "RECORD").containsEntry("record_key", "250");
            assertThat((String) row.get("error_message")).contains("SQLState 23514").doesNotContain("not-an-email");
        });
        assertThat(appDb.queryForObject("SELECT sum(record_count) FROM job_write_log WHERE job_instance_id = ?"
                + " AND scope = 'BATCH' AND status = 'SUCCEEDED'", Long.class, runId)).isEqualTo(499);

        // One email to the job's owners, with the failed row attached as CSV (keys and errors, no data).
        String subject = "[test] Contacts check: run " + runId + " PARTIAL";
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (mailsAbout(subject).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(200); // a second email would have arrived by now
        assertThat(mailsAbout(subject)).hasSize(1);
        MimeMessage mail = mailsAbout(subject).getFirst();
        assertThat(mail.getAllRecipients()).extracting(Object::toString).containsExactly("data-owners@example.com");
        assertThat(mail.getSubject()).isEqualTo("[test] Contacts check: run " + runId + " PARTIAL");
        MimeMultipart parts = (MimeMultipart) mail.getContent();
        String csv = null;
        for (int i = 0; i < parts.getCount(); i++) {
            BodyPart part = parts.getBodyPart(i);
            if (("failed-records-run-" + runId + ".csv").equals(part.getFileName())) {
                csv = new String(part.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        assertThat(csv).isNotNull()
                .contains("page,stage,scope,record_key,record_count,error,time")
                .contains("1,LOAD,RECORD,250,1,")
                .contains("SQLState 23514")
                .doesNotContain("not-an-email");
    }

    @Test
    void aRunThatDiesPartway_canBeResumed_andLoadsNothingTwice() throws Exception {
        long failedRun = runId(run("e3_resumable", null)
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.recordsLoaded").value(200))
                .andExpect(jsonPath("$.newWatermark").doesNotExist()));
        assertThat(count("dw.contacts_resumed")).isEqualTo(200);

        ApiRuns.finished(mockMvc, post("/api/runs/{id}/resume", failedRun))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobCode").value("e3_resumable"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.trigger").value("RESUME"))
                .andExpect(jsonPath("$.resumedFromRunId").value(failedRun))
                .andExpect(jsonPath("$.recordsRead").value(500))
                .andExpect(jsonPath("$.recordsLoaded").value(500))
                .andExpect(jsonPath("$.newWatermark").value("2026-01-01T08:20:00Z"));

        assertThat(count("dw.contacts_resumed")).isEqualTo(500);
        assertThat(crashOnce.writes).hasSize(500).allSatisfy((id, writes) -> assertThat(writes).hasValue(1));

        mockMvc.perform(post("/api/runs/{id}/resume", failedRun))
                .andExpect(status().isConflict());
    }

    @Test
    void aDryRun_writesNothing_andTheNextRealRunStillReadsEverything() throws Exception {
        long dryRun = runId(run("e3_dry", "{\"overrides\": {\"dryRun\": true}}")
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.dryRun").value(true))
                .andExpect(jsonPath("$.recordsLoaded").value(500))
                .andExpect(jsonPath("$.newWatermark").doesNotExist()));

        assertThat(count("dw.contacts_dry")).isZero();
        assertThat(appDb.queryForObject("SELECT count(*) FROM job_write_log WHERE job_instance_id = ?", Long.class, dryRun))
                .isZero();
        mockMvc.perform(post("/api/runs/{id}/resume", dryRun)).andExpect(status().isConflict());

        run("e3_dry", "{\"overrides\": {\"watermark\": \"2026-01-01T08:00:00Z\"}}")
                .andExpect(jsonPath("$.recordsRead").value(20));
        assertThat(count("dw.contacts_dry")).isEqualTo(20);
    }

    @Test
    void anAbandonedRun_isMarkedFailed_andResumed() throws Exception {
        JobInstance abandoned = new JobInstance();
        abandoned.setJobId(jobRepository.findByCode("e3_abandoned").orElseThrow().getId());
        abandoned.setStatus(RunStatus.RUNNING);
        abandoned.setTriggerSource(RunTrigger.SCHEDULE);
        abandoned.setStartTime(Instant.now());
        abandoned = jobInstanceRepository.save(abandoned);

        ApiRuns.finished(mockMvc, post("/api/runs/{id}/resume", abandoned.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.recordsLoaded").value(500));

        JobInstance marked = jobInstanceRepository.findById(abandoned.getId()).orElseThrow();
        assertThat(marked.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(marked.getFailureReason()).contains("stopped without finishing");
    }

    @Test
    void badRequests_areRefused() throws Exception {
        run("e3_dry", "{\"overrides\": {\"dryrun\": true}}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Unknown override 'dryrun'; only dryRun and watermark are accepted"));
        run("e3_dry", "{\"overrides\": {\"watermark\": \"yesterday\"}}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("watermark 'yesterday' is not a valid timestamp"));
        run("TestJob", "{\"overrides\": {\"dryRun\": true}}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Job 'TestJob' does not support dry runs"));
        mockMvc.perform(post("/api/runs/{id}/resume", 999_999)).andExpect(status().isNotFound());
    }

    @Test
    void failedRecords_canBeReplayed_onceTheCauseIsFixed() throws Exception {
        long runId = runId(run("e3_replay", null)
                .andExpect(jsonPath("$.status").value("PARTIAL"))
                .andExpect(jsonPath("$.recordsFailed").value(1)));
        assertThat(count("dw.contacts_replay")).isEqualTo(499);

        // The run's definition is stored for audit.
        mockMvc.perform(get("/api/runs/{id}/definition", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.definition.jobCode").value("e3_replay"))
                .andExpect(jsonPath("$.definition.tracking.logPayloads").value(true));

        // Replayed before the cause is fixed, the record fails again.
        ApiRuns.finished(mockMvc, post("/api/runs/{id}/replay", runId))
                .andExpect(jsonPath("$.status").value("PARTIAL"))
                .andExpect(jsonPath("$.trigger").value("REPLAY"))
                .andExpect(jsonPath("$.replayOfRunId").value(runId))
                .andExpect(jsonPath("$.recordsRead").value(1))
                .andExpect(jsonPath("$.recordsFailed").value(1))
                .andExpect(jsonPath("$.newWatermark").doesNotExist());

        sql("ALTER TABLE dw.contacts_replay DROP CONSTRAINT contacts_replay_email_check");
        ApiRuns.finished(mockMvc, post("/api/runs/{id}/replay", runId))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.recordsLoaded").value(1));
        assertThat(count("dw.contacts_replay")).isEqualTo(500);

        // A replay can't be resumed, and a run without logged data can't be replayed.
        long dirty = runId(run("e3_dirty", null));
        mockMvc.perform(post("/api/runs/{id}/replay", dirty))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail", org.hamcrest.Matchers.containsString("tracking.logPayloads")));
    }
}
