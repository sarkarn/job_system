package com.nns.job.system.core;

import com.nns.job.system.config.JobSystemConfig;
import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.error.JobInactiveException;
import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobService;
import com.nns.job.system.service.JobTaskInstanceService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Entry point for running a job by its code. */
@Service
public class JobRunner {

    private final Map<String, JobFactory> factories;
    private final JobService jobService;
    private final JobExecutor.Dependencies executorDependencies;

    public JobRunner(List<JobFactory> factoryBeans,
                     List<JobCatalog> catalogs,
                     JobService jobService,
                     JobInstanceService jobInstanceService,
                     JobTaskInstanceService jobTaskInstanceService,
                     @Qualifier(JobSystemConfig.TASK_EXECUTOR) AsyncTaskExecutor taskExecutor,
                     RetryPolicy defaultRetryPolicy,
                     Sleeper sleeper,
                     JobSystemProperties properties) {
        Stream<JobFactory> all = Stream.concat(factoryBeans.stream(),
                catalogs.stream().flatMap(catalog -> catalog.jobFactories().stream()));
        this.factories = all.collect(Collectors.toMap(JobFactory::jobCode, Function.identity(),
                (a, b) -> {
                    throw new IllegalStateException("Two job factories use the job code '" + a.jobCode() + "': "
                            + a.getClass().getName() + " and " + b.getClass().getName());
                }));
        this.jobService = jobService;
        this.executorDependencies = new JobExecutor.Dependencies(taskExecutor, defaultRetryPolicy, sleeper,
                properties.environment(), jobInstanceService, jobTaskInstanceService);
    }

    public Collection<JobFactory> jobFactories() {
        return factories.values();
    }

    /**
     * Runs the job and waits until all its tasks have finished.
     *
     * @return the finished job instance: SUCCEEDED, PARTIAL or FAILED
     * @throws JobNotFoundException if no job has this code
     * @throws JobInactiveException if the job is switched off
     */
    public JobInstance run(String jobCode, RunTrigger trigger) {
        JobFactory factory = factories.get(jobCode);
        if (factory == null) {
            throw new JobNotFoundException(jobCode);
        }
        JobEntity job = jobService.getByCode(jobCode);
        if (!factory.enabled() || !job.active()) {
            throw new JobInactiveException(jobCode);
        }

        // No-ops until Phase 4 turns them into a scheduled clean-up.
        executorDependencies.jobTaskInstanceService().deleteTaskInstanceOlderThanNinetyDays();
        executorDependencies.jobInstanceService().deleteJobInstanceOlderThanNinetyDays();

        return new JobExecutor(job, factory, trigger, executorDependencies).execute();
    }
}
