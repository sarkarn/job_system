package io.github.sarkarn.kheya.notify;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.core.NotificationSettings.Webhook;
import io.github.sarkarn.kheya.core.RunListener;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.core.retry.Sleeper;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import io.github.sarkarn.kheya.definition.DefinitionMasker;
import io.github.sarkarn.kheya.secret.SecretResolver;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Sends a JSON POST to a job's {@code notification.webhooks} when a run starts (STARTED), when it
 * ends with a status the webhook lists (FAILED and PARTIAL subject to alertAfter and quietFor),
 * when it succeeds after an alert (RECOVERED), and when an automatic start of the job could not happen
 * (LAUNCH_FAILED). Requests are sent off the run's thread, with a timeout and a few attempts; a
 * webhook that cannot be reached is logged and never changes the run. The body holds the run's
 * figures and failure reason, never record data. Dry runs send nothing.
 */
@Slf4j
@Component
public class WebhookNotifier implements RunListener {

    /** Requests that may wait to be sent; past this, new ones are dropped with a warning. */
    static final int QUEUE = 1_000;

    private final HttpClient http;
    private final SecretResolver secrets;
    private final Sleeper sleeper;
    private final KheyaProperties.Notification settings;
    private final String environment;
    private final Executor sender;

    @Autowired
    public WebhookNotifier(SecretResolver secrets, Sleeper sleeper, KheyaProperties properties) {
        this(HttpClient.newBuilder().connectTimeout(properties.notification().webhookTimeout()).build(),
                secrets, sleeper, properties, new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(QUEUE), runnable -> {
                    Thread thread = new Thread(runnable, "webhook-sender");
                    thread.setDaemon(true);
                    return thread;
                }));
    }

    /** @param sender runs the deliveries; tests pass a synchronous one */
    WebhookNotifier(HttpClient http, SecretResolver secrets, Sleeper sleeper, KheyaProperties properties,
                    Executor sender) {
        this.http = http;
        this.secrets = secrets;
        this.sleeper = sleeper;
        this.settings = properties.notification();
        this.environment = properties.environment();
        this.sender = sender;
    }

    @PreDestroy
    void stop() throws InterruptedException {
        if (sender instanceof ThreadPoolExecutor pool) {
            pool.shutdown();
            if (!pool.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warn("{} webhook request(s) were not sent before shutdown", pool.shutdownNow().size());
            }
        }
    }

    @Override
    public void runStarted(JobFactory job, JobInstance run) {
        if (!run.isDryRun()) {
            send(job, Webhook.STARTED, () -> body(Webhook.STARTED, job.jobName(), run));
        }
    }

    /**
     * A run ended: sends {@code event} (its status, or RECOVERED) to the webhooks that take it.
     * Called by {@link NotificationService}, which applies alertAfter and quietFor first.
     */
    public void finished(JobFactory job, JobInstance run, String event) {
        if (run.isDryRun()) {
            return;
        }
        NotificationSettings notification = job.notification();
        java.util.function.Predicate<Webhook> takes = NotificationSettings.RECOVERED.equals(event)
                ? webhook -> notification.recoveredTo(webhook.on())
                : webhook -> webhook.sendsOn(event);
        send(job, event, takes, () -> body(event, job.jobName(), run));
    }

    @Override
    public void launchFailed(String jobName, JobFactory job, RunTrigger trigger, String reason) {
        if (job == null) {
            return;
        }
        send(job, Webhook.LAUNCH_FAILED, () -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("event", "LAUNCH_FAILED");
            body.put("jobName", jobName);
            body.put("trigger", trigger);
            body.put("environment", environment);
            body.put("time", Instant.now());
            body.put("reason", reason);
            return body;
        });
    }

    private void send(JobFactory job, String event, java.util.function.Supplier<Map<String, Object>> body) {
        send(job, event, webhook -> webhook.sendsOn(event), body);
    }

    private void send(JobFactory job, String event, java.util.function.Predicate<Webhook> takes,
                      java.util.function.Supplier<Map<String, Object>> body) {
        NotificationSettings notification = job.notification();
        if (notification == null) {
            return;
        }
        for (Webhook webhook : notification.webhooks()) {
            if (!takes.test(webhook)) {
                continue;
            }
            String json;
            try {
                json = ConfigMapper.mapper().writeValueAsString(body.get());
            } catch (RuntimeException ex) {
                log.warn("Could not write the {} webhook of job '{}': {}", event, job.jobName(), ex.toString());
                continue;
            }
            try {
                sender.execute(() -> deliver(job.jobName(), event, webhook, json));
            } catch (RejectedExecutionException ex) {
                log.warn("Dropped the {} webhook of job '{}' to {}: too many webhooks waiting", event, job.jobName(),
                        DefinitionMasker.maskUrl(webhook.url()));
            }
        }
    }

    Map<String, Object> body(String event, String jobName, JobInstance run) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", event);
        body.put("jobName", jobName);
        body.put("runId", run.getId());
        body.put("status", run.getStatus());
        body.put("trigger", run.getTriggerSource());
        body.put("environment", environment);
        body.put("startTime", run.getStartTime());
        body.put("endTime", run.getEndTime());
        if (run.getStartTime() != null && run.getEndTime() != null) {
            body.put("durationMs", Duration.between(run.getStartTime(), run.getEndTime()).toMillis());
        }
        body.put("recordsRead", run.getRecordsRead());
        body.put("recordsLoaded", run.getRecordsLoaded());
        body.put("recordsFailed", run.getRecordsFailed());
        body.put("failureReason", run.getFailureReason());
        body.put("outputs", io.github.sarkarn.kheya.core.RunOutputs.read(run.getOutputs()));
        body.put("triggeredByRunId", run.getTriggeredByRunId());
        body.put("scheduledFor", run.getScheduledFor());
        body.put("runUrl", stripTrailingSlash(settings.publicUrl()) + "/api/v1/runs/" + run.getId());
        return body;
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** Sends one request, retrying network errors, 408, 429 and 5xx answers. */
    void deliver(String jobName, String event, Webhook webhook, String json) {
        String where = DefinitionMasker.maskUrl(webhook.url());
        HttpRequest request;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(webhook.url()))
                    .timeout(settings.webhookTimeout())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            secrets.resolve(webhook.headers()).forEach((name, value) -> builder.header(name, String.valueOf(value)));
            request = builder.build();
        } catch (RuntimeException ex) {
            log.warn("Could not send the {} webhook of job '{}' to {}: {}", event, jobName, where, ex.getMessage());
            return;
        }
        int attempts = settings.webhookAttempts();
        for (int attempt = 1; attempt <= attempts; attempt++) {
            String problem;
            try {
                int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                if (status < 300) {
                    log.debug("Sent the {} webhook of job '{}' to {}", event, jobName, where);
                    return;
                }
                problem = "HTTP " + status;
                if (status != 408 && status != 429 && status < 500) {
                    log.warn("The {} webhook of job '{}' to {} was refused: {}", event, jobName, where, problem);
                    return;
                }
            } catch (IOException ex) {
                problem = ex.getClass().getSimpleName();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            if (attempt == attempts) {
                log.warn("Gave up on the {} webhook of job '{}' to {} after {} attempt(s): {}", event, jobName, where,
                        attempts, problem);
                return;
            }
            try {
                sleeper.sleep(Duration.ofSeconds(attempt));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
