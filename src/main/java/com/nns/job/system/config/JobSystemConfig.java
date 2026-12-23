package com.nns.job.system.config;

import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

@Slf4j
@Configuration
@EnableScheduling
public class JobSystemConfig {

    public static final String TASK_EXECUTOR = "jobTaskExecutor";
    public static final String RUN_EXECUTOR = "jobRunExecutor";

    /**
     * One bounded pool for the tasks of every job. When the pool and its queue are full, the
     * thread that submits the task runs it itself, which slows submission down instead of
     * rejecting tasks. Once the pool is shut down, submitting throws, so the job fails rather
     * than waiting for a task that will never run.
     */
    // Both pools @DependsOn the database beans their threads use. A bean is destroyed after the
    // beans that depend on it, so the database stays up while the pools stop and runs save their end.

    @Bean(name = TASK_EXECUTOR)
    @DependsOn({"dataSource", "entityManagerFactory", "dataSourceRegistry"})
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
     * The pool that coordinates runs: one thread per run, waiting for its tasks. Bounded, so a
     * burst of starts queues up and, past the queue, is refused (the API answers 503). On shutdown
     * the run threads are interrupted, which cancels their runs.
     */
    @Bean(name = RUN_EXECUTOR)
    @DependsOn({"dataSource", "entityManagerFactory", "dataSourceRegistry"})
    public ThreadPoolTaskExecutor jobRunExecutor(JobSystemProperties properties) {
        JobSystemProperties.RunSettings runs = properties.runs();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("job-run-");
        executor.setCorePoolSize(runs.maxConcurrent());
        executor.setMaxPoolSize(runs.maxConcurrent());
        executor.setQueueCapacity(runs.queueCapacity());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(60);
        return executor;
    }

    /** Runs cron schedules, the stale-run sweep and the retention clean-up. */
    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("job-scheduler-");
        scheduler.setPoolSize(2);
        scheduler.setErrorHandler(error -> log.error("A scheduled job-system task failed", error));
        return scheduler;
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
