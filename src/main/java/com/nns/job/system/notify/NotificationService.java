package com.nns.job.system.notify;

import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.NotificationSettings;
import com.nns.job.system.core.RunListener;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.WriteLogService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Tells a job's {@code notification.to} about runs that end in one of its {@code notification.on}
 * statuses, with a CSV of failed records when there are any. Dry runs never notify. A notification
 * that cannot be sent is logged; it never changes the run.
 */
@Slf4j
@Component
public class NotificationService implements RunListener {

    /** At most this many failed records go in the attachment. */
    static final int MAX_CSV_ROWS = 10_000;

    private final Notifier notifier;
    private final WriteLogService writeLog;
    private final String environment;

    public NotificationService(Notifier notifier, WriteLogService writeLog, JobSystemProperties properties) {
        this.notifier = notifier;
        this.writeLog = writeLog;
        this.environment = properties.environment();
    }

    @Override
    public void runFinished(JobFactory job, JobInstance run) {
        NotificationSettings settings = job.notification();
        if (settings == null || run.isDryRun() || !settings.notifiesOn(run.getStatus())) {
            return;
        }
        try {
            notifier.send(build(job.jobCode(), settings, run));
        } catch (Exception ex) {
            log.warn("Could not send the notification for run {} of job '{}': {}", run.getId(), job.jobCode(),
                    ex.toString());
        }
    }

    private Notification build(String jobCode, NotificationSettings settings, JobInstance run) {
        String title = settings.subject() != null ? settings.subject() : jobCode;
        String subject = "[" + environment + "] " + title + ": run " + run.getId() + " " + run.getStatus();

        StringBuilder body = new StringBuilder()
                .append("Job: ").append(jobCode).append('\n')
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
                body.append(". All of them: GET /api/runs/").append(run.getId()).append("/failures\n");
            }
        }
        return new Notification(settings.to(), subject, body.toString(), attachment);
    }
}
