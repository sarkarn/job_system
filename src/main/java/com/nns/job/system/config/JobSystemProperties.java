package com.nns.job.system.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Settings under the {@code job-system.*} prefix.
 *
 * @param environment name recorded on every run, and the environments/&lt;name&gt;.yml file applied to job definitions
 */
@ConfigurationProperties("job-system")
public record JobSystemProperties(@DefaultValue("local") String environment,
                                  @DefaultValue TaskSettings task,
                                  @DefaultValue PoolSettings pool,
                                  @DefaultValue Definitions definitions,
                                  @DefaultValue RunSettings runs,
                                  @DefaultValue Retention retention,
                                  @DefaultValue Security security,
                                  @DefaultValue Notification notification,
                                  @DefaultValue Scheduling scheduling) {

    /**
     * How runs are started and watched.
     *
     * @param maxConcurrent how many runs can be in progress at once; more starts wait in the queue
     * @param queueCapacity how many starts can wait; past this a start is refused (503)
     * @param sweepInterval how often to look for abandoned runs and runs over {@code maxDuration}
     * @param maxDuration   a run still going after this long is cancelled
     */
    public record RunSettings(@DefaultValue("4") int maxConcurrent,
                              @DefaultValue("100") int queueCapacity,
                              @DefaultValue("1m") Duration sweepInterval,
                              @DefaultValue("6h") Duration maxDuration) {
    }

    /**
     * How long finished runs are kept.
     *
     * @param keep how old a finished run must be before it is deleted
     * @param cron when the clean-up runs (UTC); "-" turns it off
     */
    public record Retention(@DefaultValue("90d") Duration keep,
                            @DefaultValue("0 30 3 * * *") String cron) {
    }

    /**
     * API access.
     *
     * @param apiKeys keys accepted in the X-API-Key header (env JOB_API_KEYS, comma separated).
     *                With none, the API is open in the local environment and startup fails elsewhere.
     */
    public record Security(@DefaultValue List<String> apiKeys) {
    }

    /** @param from sender address of notification emails (env JOB_MAIL_FROM) */
    public record Notification(@DefaultValue("job-system@localhost") String from) {
    }

    /** @param enabled whether jobs with a schedule are started by cron */
    public record Scheduling(@DefaultValue("true") boolean enabled) {
    }

    /**
     * Where pipeline job definitions are read from: a classpath: or file: folder holding
     * connections.yml, templates.yml, job-types.yml, jobs/*.yml and environments/&lt;env&gt;.yml.
     */
    public record Definitions(@DefaultValue("classpath:job-definitions/") String location) {
    }

    /**
     * Default retry policy for tasks; a job can override it (JobFactory.retryPolicy()).
     * See RetryPolicy for what each setting means.
     */
    public record TaskSettings(@DefaultValue("3") int maxAttempts,
                               @DefaultValue({"10s", "30s", "60s"}) List<Duration> backoff,
                               @DefaultValue("0.25") double jitter,
                               @DefaultValue("5m") Duration maxDelay,
                               @DefaultValue("true") boolean retryUnclassified) {
    }

    /** The one thread pool shared by the tasks of all jobs. */
    public record PoolSettings(@DefaultValue("10") int coreSize,
                               @DefaultValue("10") int maxSize,
                               @DefaultValue("500") int queueCapacity) {
    }
}
