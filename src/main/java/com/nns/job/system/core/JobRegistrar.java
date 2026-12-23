package com.nns.job.system.core;

import com.nns.job.system.service.JobService;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * At startup, makes sure every job defined in code has a JOB row. Runs once all beans exist
 * (so Flyway has migrated the schema) and before the web server accepts requests.
 */
@Component
public class JobRegistrar implements SmartInitializingSingleton {

    private final JobRunner jobRunner;
    private final JobService jobService;

    public JobRegistrar(JobRunner jobRunner, JobService jobService) {
        this.jobRunner = jobRunner;
        this.jobService = jobService;
    }

    @Override
    public void afterSingletonsInstantiated() {
        for (JobFactory factory : jobRunner.jobFactories()) {
            jobService.registerIfMissing(factory.jobCode(), factory.jobName(), factory.jobType());
        }
    }
}
