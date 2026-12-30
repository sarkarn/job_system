package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.core.retry.Sleeper;
import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import io.github.sarkarn.kheya.service.JobTaskInstanceService;
import org.slf4j.MDC;

import java.util.concurrent.Callable;
import java.util.function.Consumer;

/** Runs one task of one job instance on the task thread pool. */
public class JobTaskExecutor extends AbstractJobTaskExecutor implements Callable<JobTaskResult> {

    private final JobTaskInstance jobTaskInstance = new JobTaskInstance();
    private final JobTaskInstanceService jobTaskInstanceService;
    private final RunControl run;

    JobTaskExecutor(Task task, RunControl run, RetryPolicy retryPolicy, Sleeper sleeper,
                    Consumer<Exception> onRetry, JobTaskInstanceService jobTaskInstanceService) {
        super(task, retryPolicy, sleeper, onRetry);
        this.jobTaskInstanceService = jobTaskInstanceService;
        this.run = run;
        jobTaskInstance.setJobInstanceId(run.runId());
        task.setJobTaskInstance(jobTaskInstance);
        task.setProgressSink(jobTaskInstanceService::saveProgress);
    }

    /** What the task had recorded on its task instance; read after it has finished. */
    JobTaskResult recorded() {
        return new JobTaskResult(jobTaskInstance.getRecordsRead(), jobTaskInstance.getRecordsLoaded(),
                jobTaskInstance.getRecordsFailed(), jobTaskInstance.getPages());
    }

    @Override
    public JobTaskResult call() throws Exception {
        boolean entered = run.enter();
        MDC.put(JobExecutor.MDC_JOB, run.jobName());
        MDC.put(JobExecutor.MDC_RUN, String.valueOf(run.runId()));
        try {
            return executeWith(new JobTaskInstanceLifeCycleCallback(jobTaskInstance, jobTaskInstanceService),
                    run::isCancelled);
        } finally {
            if (entered) {
                MDC.remove(JobExecutor.MDC_JOB);
                MDC.remove(JobExecutor.MDC_RUN);
                run.exit();
            }
        }
    }
}
