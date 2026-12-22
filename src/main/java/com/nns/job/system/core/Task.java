package com.nns.job.system.core;

import com.nns.job.system.db.entity.JobTaskInstance;
import lombok.Getter;
import lombok.Setter;

/**
 * One unit of work in a job. A new Task object is created for every run (see JobFactory).
 */
@Getter
@Setter
public abstract class Task {

    private JobTaskInstancePostExecuteCallback jobTaskInstancePostExecuteCallback;
    private JobTaskInstance jobTaskInstance;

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
}
