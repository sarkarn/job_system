package com.nns.job.system.config;

import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class JobSystemConfig {

    public static final String TASK_EXECUTOR = "jobTaskExecutor";

    /**
     * One bounded pool for the tasks of every job. When the pool and its queue are full, the
     * thread that submits the task runs it itself, which slows submission down instead of
     * rejecting tasks. Once the pool is shut down, submitting throws, so the job fails rather
     * than waiting for a task that will never run.
     */
    @Bean(name = TASK_EXECUTOR)
    public ThreadPoolTaskExecutor jobTaskExecutor(JobSystemProperties properties) {
        JobSystemProperties.PoolSettings pool = properties.pool();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("job-task-");
        executor.setCorePoolSize(pool.coreSize());
        executor.setMaxPoolSize(pool.maxSize());
        executor.setQueueCapacity(pool.queueCapacity());
        executor.setRejectedExecutionHandler(JobSystemConfig::runInCallerUnlessShutDown);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        return executor;
    }

    /**
     * Like {@link ThreadPoolExecutor.CallerRunsPolicy}, except that after shutdown it throws.
     * CallerRunsPolicy silently drops the task then, which would leave its Future incomplete forever.
     */
    static void runInCallerUnlessShutDown(Runnable task, ThreadPoolExecutor executor) {
        if (executor.isShutdown()) {
            throw new RejectedExecutionException("The job task pool is shut down");
        }
        task.run();
    }

    /** The retry policy for jobs that don't define their own. */
    @Bean
    public RetryPolicy defaultRetryPolicy(JobSystemProperties properties) {
        JobSystemProperties.TaskSettings task = properties.task();
        return new RetryPolicy(task.maxAttempts(), task.backoff(), task.jitter(), task.maxDelay(),
                task.retryUnclassified());
    }

    @Bean
    public Sleeper sleeper() {
        return Sleeper.THREAD_SLEEP;
    }
}
