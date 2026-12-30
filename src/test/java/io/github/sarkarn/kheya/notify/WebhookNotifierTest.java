package io.github.sarkarn.kheya.notify;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.core.NotificationSettings.Webhook;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import io.github.sarkarn.kheya.secret.SecretResolver;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Phase 6.5: webhooks are sent on the events they list, with secret headers, and retried on server errors. */
class WebhookNotifierTest {

    /** What the test server received. */
    record Received(String path, String body, String authorization) {
    }

    private HttpServer server;
    private final ConcurrentLinkedQueue<Received> received = new ConcurrentLinkedQueue<>();
    private final AtomicInteger failuresLeft = new AtomicInteger();
    private volatile int failureStatus = 500;
    private final List<Duration> sleeps = new ArrayList<>();
    private WebhookNotifier notifier;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(new Received(exchange.getRequestURI().getPath(), body,
                    exchange.getRequestHeaders().getFirst("Authorization")));
            int status = failuresLeft.getAndDecrement() > 0 ? failureStatus : 204;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        MockEnvironment environment = new MockEnvironment().withProperty("secret.hook-token", "Bearer s3cret");
        KheyaProperties properties = io.github.sarkarn.kheya.TestProperties.with(Duration.ofHours(6),
                new KheyaProperties.Notification("jobs@example.com", "https://jobs.example.com/", Duration.ofSeconds(5), 3));
        notifier = new WebhookNotifier(HttpClient.newHttpClient(), new SecretResolver(environment), sleeps::add,
                properties, Runnable::run);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private static JobFactory job(Webhook... webhooks) {
        NotificationSettings notification = new NotificationSettings(null, null, null, List.of(webhooks));
        return new JobFactory() {
            @Override
            public String jobName() {
                return "customers";
            }

            @Override
            public NotificationSettings notification() {
                return notification;
            }

            @Override
            public List<Task> createTasks() {
                return List.of();
            }
        };
    }

    private static JobInstance run(RunStatus status) {
        JobInstance run = new JobInstance();
        run.setId(42L);
        run.setStatus(status);
        run.setTriggerSource(RunTrigger.SCHEDULE);
        run.setStartTime(Instant.parse("2026-12-29T02:00:00Z"));
        run.setEndTime(Instant.parse("2026-12-29T02:01:30Z"));
        run.setRecordsRead(10);
        run.setRecordsLoaded(9);
        run.setRecordsFailed(1);
        run.setFailureReason("1 record failed");
        run.setScheduledFor(Instant.parse("2026-12-29T02:00:00Z"));
        return run;
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFinishedRun_isPosted_withItsFiguresAndALink_andTheSecretHeader() {
        JobFactory job = job(new Webhook(url("/hook"), List.of("PARTIAL"), Map.of("Authorization", Map.of("secret", "hook-token"))));

        finished(job, run(RunStatus.PARTIAL));

        assertThat(received).singleElement().satisfies(request -> {
            assertThat(request.path()).isEqualTo("/hook");
            assertThat(request.authorization()).isEqualTo("Bearer s3cret");
            Map<String, Object> body = ConfigMapper.mapper().readValue(request.body(), Map.class);
            assertThat(body).containsEntry("event", "PARTIAL").containsEntry("jobName", "customers")
                    .containsEntry("runId", 42).containsEntry("status", "PARTIAL").containsEntry("trigger", "SCHEDULE")
                    .containsEntry("durationMs", 90_000).containsEntry("recordsFailed", 1)
                    .containsEntry("failureReason", "1 record failed")
                    .containsEntry("scheduledFor", "2026-12-29T02:00:00Z")
                    .containsEntry("runUrl", "https://jobs.example.com/api/v1/runs/42");
        });
    }

    @Test
    void onlyTheListedEvents_areSent_andDryRunsNever() {
        JobFactory job = job(new Webhook(url("/failed"), null, null),
                new Webhook(url("/started"), List.of("STARTED"), null));

        notifier.runStarted(job, run(RunStatus.RUNNING));
        finished(job, run(RunStatus.SUCCEEDED)); // the default list is PARTIAL, FAILED, LAUNCH_FAILED
        finished(job, run(RunStatus.FAILED));
        JobInstance dryRun = run(RunStatus.FAILED);
        dryRun.setDryRun(true);
        finished(job, dryRun);
        notifier.launchFailed("customers", job, RunTrigger.CHAIN, "Job 'customers' is switched off");

        assertThat(received).extracting(Received::path).containsExactly("/started", "/failed", "/failed");
        assertThat(received.stream().toList().get(2).body()).contains("\"event\":\"LAUNCH_FAILED\"")
                .contains("\"trigger\":\"CHAIN\"").contains("switched off");
    }

    @Test
    void serverErrors_areRetried_upToTheAttempts_butARefusalIsNot() {
        JobFactory job = job(new Webhook(url("/hook"), List.of("FAILED"), null));

        failuresLeft.set(2);
        finished(job, run(RunStatus.FAILED));
        assertThat(received).hasSize(3); // two 500s, then 204
        assertThat(sleeps).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));

        received.clear();
        failuresLeft.set(10);
        finished(job, run(RunStatus.FAILED));
        assertThat(received).hasSize(3); // gives up after 3 attempts; logged, nothing thrown

        received.clear();
        failureStatus = 400;
        failuresLeft.set(10);
        finished(job, run(RunStatus.FAILED));
        assertThat(received).hasSize(1);
    }

    @Test
    void webhookSettings_areChecked_whenTheDefinitionLoads() {
        assertThatThrownBy(() -> new Webhook("ftp://hooks.example.com", null, null))
                .hasMessage("notification.webhooks: url must be an http or https URL with a host");
        assertThatThrownBy(() -> new Webhook("https://hooks.example.com", List.of("DONE"), null))
                .hasMessageStartingWith("notification.webhooks.on: 'DONE' is not one of");
        assertThatThrownBy(() -> new Webhook("https://hooks.example.com", null, Map.of("X-Count", 3)))
                .hasMessage("notification.webhooks.headers.X-Count must be a string or {\"secret\": \"name\"}");
        assertThatThrownBy(() -> new NotificationSettings(null, null, null, null))
                .hasMessage("notification needs at least one address in \"to\" or one webhook");
    }

    /** What NotificationService does when a run ends and no alert threshold holds the message back. */
    private void finished(io.github.sarkarn.kheya.core.JobFactory job, JobInstance run) {
        notifier.finished(job, run, run.getStatus().name());
    }
}
