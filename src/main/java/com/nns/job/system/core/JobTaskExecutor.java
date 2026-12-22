package com.nns.job.system.core;

import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.service.JobTaskInstanceService;

import java.util.concurrent.Callable;

/** Runs one task of one job instance on the task thread pool. */
public class JobTaskExecutor extends AbstractJobTaskExecutor implements Callable<JobTaskResult> {

    private final JobTaskInstance jobTaskInstance = new JobTaskInstance();
    private final JobTaskInstanceService jobTaskInstanceService;

    JobTaskExecutor(Task task, Long jobId, Long jobInstanceId, RetrySettings retrySettings,
                    JobTaskInstanceService jobTaskInstanceService) {
        super(task, retrySettings);
        this.jobTaskInstanceService = jobTaskInstanceService;
        jobTaskInstance.setJobId(jobId);
        jobTaskInstance.setJobInstanceId(jobInstanceId);
        task.setJobTaskInstance(jobTaskInstance);
    }

    @Override
    public JobTaskResult call() throws Exception {
        return executeWith(new JobTaskInstanceLifeCycleCallback(jobTaskInstance, jobTaskInstanceService));
    }
}
