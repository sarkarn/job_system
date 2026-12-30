package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import lombok.Getter;
import lombok.Setter;

/**
 * One unit of work in a job. A new Task object is created for every run (see JobFactory).
 */
@Getter
@Setter
public abstract class Task {

    /** Progress is saved at most this often, except the first report and a report of 1. */
    static final java.time.Duration PROGRESS_INTERVAL = java.time.Duration.ofSeconds(1);

    private JobTaskInstancePostExecuteCallback jobTaskInstancePostExecuteCallback;
    private JobTaskInstance jobTaskInstance;
    /** Saves the task's progress; set by the job executor. */
    private java.util.function.Consumer<JobTaskInstance> progressSink;
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private long progressSavedAt;

    /** The run's outputs; set by the job executor. */
    @lombok.Getter(lombok.AccessLevel.NONE)
    private RunOutputs runOutputs;

    public Task(JobTaskInstancePostExecuteCallback jobTaskInstancePostExecuteCallback) {
        this.jobTaskInstancePostExecuteCallback = jobTaskInstancePostExecuteCallback;
    }

    /**
     * Does the work. If it throws and the retry policy allows, it is called again <em>on the same
     * object</em>, so it must not rely on state left behind by a failed attempt: reset what it needs
     * at the start, and make the work safe to repeat (upserts rather than inserts, for example).
     *
     * <p>If the thread is interrupted, the run is being cancelled: stop and let the
     * InterruptedException propagate (or restore the interrupt flag); the task is not retried.
     */
    public abstract JobTaskResult execute() throws Exception;

    /**
     * Says how far the task is, for GET /api/v1/runs/{id}: {@code fraction} from 0 to 1, and what it is
     * doing. Saved at most once a second; cheap to call often. The message must not hold record values.
     */
    protected final void progress(double fraction, String message) {
        if (jobTaskInstance == null) {
            return;
        }
        double clamped = Double.isNaN(fraction) ? 0 : Math.clamp(fraction, 0.0, 1.0);
        jobTaskInstance.setProgress(Math.round(clamped * 1000) / 1000.0);
        jobTaskInstance.setProgressMessage(message == null ? null
                : message.length() > 500 ? message.substring(0, 500) : message);
        long now = System.nanoTime();
        if (progressSink != null && jobTaskInstance.getId() != null
                && (progressSavedAt == 0 || clamped >= 1.0 || now - progressSavedAt >= PROGRESS_INTERVAL.toNanos())) {
            progressSavedAt = now;
            progressSink.accept(jobTaskInstance);
        }
    }

    /**
     * Sets one of the run's outputs, such as {@code output("rowCount", n)}: a small result (a string,
     * number or boolean) shown with the run and passed on by chains as {@code {{upstream.rowCount}}}.
     * Not for record data. See {@link RunOutputs}.
     */
    protected final void output(String key, Object value) {
        if (runOutputs != null) {
            runOutputs.put(key, value);
        }
    }
}
