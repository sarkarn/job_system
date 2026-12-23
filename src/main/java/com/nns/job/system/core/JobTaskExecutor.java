package com.nns.job.system.core;

import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.service.JobTaskInstanceService;

import java.util.concurrent.Callable;

/** Runs one task of one job instance on the task thread pool. */
public class JobTaskExecutor extends AbstractJobTaskExecutor implements Callable<JobTaskResult> {

    private final JobTaskInstance jobTaskInstance = new JobTaskInstance();
    private final JobTaskInstanceService jobTaskInstanceService;

    JobTaskExecutor(Task task, Long jobId, Long jobInstanceId, RetryPolicy retryPolicy, Sleeper sleeper,
                    JobTaskInstanceService jobTaskInstanceService) {
        super(task, retryPolicy, sleeper);
        this.jobTaskInstanceService = jobTaskInstanceService;
        jobTaskInstance.setJobId(jobId);
        jobTaskInstance.setJobInstanceId(jobInstanceId);
        task.setJobTaskInstance(jobTaskInstance);
    }

    /** What the task had recorded on its task instance; read after it has finished. */
    JobTaskResult recorded() {
        return new JobTaskResult(jobTaskInstance.getRecordsRead(), jobTaskInstance.getRecordsLoaded(),
                jobTaskInstance.getRecordsFailed(), jobTaskInstance.getPages());
    }

    @Override
    public JobTaskResult call() throws Exception {
        return executeWith(new JobTaskInstanceLifeCycleCallback(jobTaskInstance, jobTaskInstanceService));
    }
}
