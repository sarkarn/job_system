package io.github.sarkarn.kheya.notify;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.core.RunListener;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.service.WriteLogService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Tells a job's {@code notification.to} about runs that end in one of its {@code notification.on}
 * statuses, with a CSV of failed records when there are any, and has its webhooks told too. FAILED
 * and PARTIAL messages wait for {@code alertAfter} failures in a row and respect {@code quietFor};
 * a success after an alert sends RECOVERED (see {@link AlertGate}). Dry runs never notify. A
 * notification that cannot be sent is logged; it never changes the run.
 */
@Slf4j
@Component
public class NotificationService implements RunListener {

    /** At most this many failed records go in the attachment. */
    static final int MAX_CSV_ROWS = 10_000;

    private final Notifier notifier;
    private final WriteLogService writeLog;
    private final String environment;
    private final AlertGate alerts;
    private final WebhookNotifier webhooks;

    public NotificationService(Notifier notifier, WriteLogService writeLog, KheyaProperties properties,
                               AlertGate alerts, WebhookNotifier webhooks) {
        this.alerts = alerts;
        this.webhooks = webhooks;
        this.notifier = notifier;
        this.writeLog = writeLog;
        this.environment = properties.environment();
    }

    @Override
    public void runFinished(JobFactory job, JobInstance run) {
        NotificationSettings settings = job.notification();
        if (settings == null || run.isDryRun()) {
            return;
        }
        AlertGate.Decision decision = alerts.decide(job.jobName(), settings, run);
        RunStatus status = run.getStatus();
        boolean failure = status == RunStatus.FAILED || status == RunStatus.PARTIAL;
        if (!failure || decision.alert()) {
            if (settings.notifiesOn(status)) {
                send(job, run, () -> build(job.jobName(), settings, run));
            }
            webhooks.finished(job, run, status.name());
        }
        if (decision.recovered()) {
            if (settings.emailsRecovered()) {
                send(job, run, () -> recovered(job.jobName(), settings, run));
            }
            webhooks.finished(job, run, NotificationSettings.RECOVERED);
        }
    }

    private void send(JobFactory job, JobInstance run, java.util.function.Supplier<Notification> message) {
        try {
            notifier.send(message.get());
        } catch (Exception ex) {
            log.warn("Could not send the notification for run {} of job '{}': {}", run.getId(), job.jobName(),
                    ex.toString());
        }
    }

    private Notification recovered(String jobName, NotificationSettings settings, JobInstance run) {
        String title = settings.subject() != null ? settings.subject() : jobName;
        String subject = "[" + environment + "] " + title + ": run " + run.getId() + " " + NotificationSettings.RECOVERED;
        String body = "Job: " + jobName + '\n'
                + "Run: " + run.getId() + " (" + run.getTriggerSource() + ")\n"
                + "Environment: " + environment + '\n'
                + "Status: " + run.getStatus() + ": the job works again after the failures it was alerted for\n"
                + "Started: " + run.getStartTime() + '\n'
                + "Ended: " + run.getEndTime() + '\n';
        return new Notification(settings.to(), subject, body, null);
    }

    private Notification build(String jobName, NotificationSettings settings, JobInstance run) {
        String title = settings.subject() != null ? settings.subject() : jobName;
        String subject = "[" + environment + "] " + title + ": run " + run.getId() + " " + run.getStatus();

        StringBuilder body = new StringBuilder()
                .append("Job: ").append(jobName).append('\n')
                .append("Run: ").append(run.getId()).append(" (").append(run.getTriggerSource()).append(")\n")
                .append("Environment: ").append(environment).append('\n')
                .append("Status: ").append(run.getStatus()).append('\n')
                .append("Started: ").append(run.getStartTime()).append('\n')
                .append("Ended: ").append(run.getEndTime()).append('\n')
                .append("Records: read ").append(run.getRecordsRead()).append(", loaded ").append(run.getRecordsLoaded())
                .append(", failed ").append(run.getRecordsFailed()).append('\n');
        if (run.getFailureReason() != null) {
            body.append("Reason: ").append(run.getFailureReason()).append('\n');
        }

        Notification.Attachment attachment = null;
        if (run.getRecordsFailed() > 0) {
            List<WriteLogService.FailedWrite> failures = writeLog.failures(run.getId(), MAX_CSV_ROWS);
            if (!failures.isEmpty()) {
                attachment = new Notification.Attachment("failed-records-run-" + run.getId() + ".csv", "text/csv",
                        FailedRecordsCsv.write(failures));
                long total = writeLog.failureCount(run.getId());
                body.append('\n').append("Failed records are attached");
                if (total > failures.size()) {
                    body.append(" (the first ").append(failures.size()).append(" of ").append(total).append(')');
                }
                body.append(". All of them: GET /api/v1/runs/").append(run.getId()).append("/failures\n");
            }
        }
        return new Notification(settings.to(), subject, body.toString(), attachment);
    }
}
