package com.nns.job.system.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Settings under the {@code job-system.*} prefix.
 *
 * @param environment name recorded on every run, and the environments/&lt;name&gt;.json file applied to job definitions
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
                                  @DefaultValue Scheduling scheduling,
                                  @DefaultValue CircuitBreakerSettings circuitBreaker,
                                  @DefaultValue RunLog runLog) {

    @ConstructorBinding
    public JobSystemProperties {
    }

    /** For tests and code written before run logs. */
    public JobSystemProperties(String environment, TaskSettings task, PoolSettings pool, Definitions definitions,
                               RunSettings runs, Retention retention, Security security, Notification notification,
                               Scheduling scheduling, CircuitBreakerSettings circuitBreaker) {
        this(environment, task, pool, definitions, runs, retention, security, notification, scheduling, circuitBreaker,
                new RunLog(true, 5000, List.of("com.nns.job.system")));
    }

    /**
     * Each run's log lines, kept with the run (GET /api/runs/{id}/log).
     *
     * @param enabled  false keeps no run logs
     * @param maxLines most lines kept per run; a last line says how many more were dropped
     * @param loggers  the loggers (name prefixes) whose lines are kept, besides the packages of the
     *                 application's TaskFactory, GenericHandler and RecordHook beans. Library loggers
     *                 are left out by default: their messages can quote record values.
     */
    public record RunLog(@DefaultValue("true") boolean enabled,
                         @DefaultValue("5000") int maxLines,
                         @DefaultValue("com.nns.job.system") List<String> loggers) {

        public RunLog {
            if (maxLines < 1) {
                throw new IllegalArgumentException("job-system.run-log.max-lines must be at least 1");
            }
            loggers = loggers == null ? List.of() : List.copyOf(loggers);
        }
    }

    /**
     * How runs are started and watched.
     *
     * @param maxConcurrent how many runs can be in progress at once; more starts wait in the queue
     * @param queueCapacity how many starts can wait; past this a start is refused (503)
     * @param sweepInterval how often to look for abandoned runs and runs over {@code maxDuration}
     * @param maxDuration   a run still going after this long is cancelled
     * @param nodeId        names this application process on its runs; must differ between nodes.
     *                      Blank means host name and server port
     * @param heartbeatInterval how often a node stamps its runs as alive and picks up cancel requests
     * @param heartbeatTimeout  a RUNNING run not stamped for this long belongs to a node that stopped
     */
    public record RunSettings(@DefaultValue("4") int maxConcurrent,
                              @DefaultValue("100") int queueCapacity,
                              @DefaultValue("1m") Duration sweepInterval,
                              @DefaultValue("6h") Duration maxDuration,
                              @DefaultValue("") String nodeId,
                              @DefaultValue("10s") Duration heartbeatInterval,
                              @DefaultValue("2m") Duration heartbeatTimeout) {

        @ConstructorBinding
        public RunSettings {
            if (heartbeatTimeout.compareTo(heartbeatInterval.multipliedBy(3)) < 0) {
                throw new IllegalArgumentException("job-system.runs.heartbeat-timeout must be at least three"
                        + " heartbeat intervals, so a busy node is not taken for a stopped one");
            }
        }

        /** For tests and code that only care about the first settings. */
        public RunSettings(int maxConcurrent, int queueCapacity, Duration sweepInterval, Duration maxDuration) {
            this(maxConcurrent, queueCapacity, sweepInterval, maxDuration, "", Duration.ofSeconds(10), Duration.ofMinutes(2));
        }
    }

    /**
     * How long finished runs are kept.
     *
     * @param keep      how old a finished run must be before it is deleted
     * @param cron      when the clean-up runs (UTC); "-" turns it off
     * @param auditKeep how old an audit entry must be before it is deleted; longer than runs, since
     *                  it records who changed what
     */
    public record Retention(@DefaultValue("90d") Duration keep,
                            @DefaultValue("0 30 3 * * *") String cron,
                            @DefaultValue("365d") Duration auditKeep) {

        @ConstructorBinding
        public Retention {
        }

        public Retention(Duration keep, String cron) {
            this(keep, cron, Duration.ofDays(365));
        }
    }

    /**
     * API access.
     *
     * @param apiKeys keys accepted in the X-API-Key header (env JOB_API_KEYS, comma separated), each
     *                with role ADMIN and named key-1, key-2, ... in the order given
     * @param keys    named keys with a role: {@code job-system.security.keys[0].name}, {@code .role}
     *                (READ, OPERATE or ADMIN) and {@code .key}, the key itself, from an environment
     *                variable or secret store. With no key of either kind, the API is open in the
     *                local environment and startup fails elsewhere.
     */
    public record Security(@DefaultValue List<String> apiKeys, @DefaultValue List<NamedKey> keys) {

        @ConstructorBinding
        public Security {
            apiKeys = apiKeys == null ? List.of() : apiKeys.stream().map(String::trim).filter(k -> !k.isEmpty()).toList();
            keys = keys == null ? List.of() : List.copyOf(keys);
            java.util.Set<String> names = new java.util.HashSet<>();
            for (int i = 0; i < apiKeys.size(); i++) {
                names.add("key-" + (i + 1));
            }
            java.util.Set<String> values = new java.util.HashSet<>(apiKeys);
            for (NamedKey key : keys) {
                if (!names.add(key.name())) {
                    throw new IllegalArgumentException("job-system.security.keys: the name '" + key.name()
                            + "' is used twice (the keys in api-keys are named key-1, key-2, ...)");
                }
                if (!values.add(key.key())) {
                    throw new IllegalArgumentException("job-system.security.keys: key '" + key.name()
                            + "' has the same value as another key");
                }
            }
        }

        public Security(List<String> apiKeys) {
            this(apiKeys, List.of());
        }

        /** Whether any key is set; without one the API is open (local environment only). */
        public boolean hasKeys() {
            return !apiKeys.isEmpty() || !keys.isEmpty();
        }

        /**
         * A named API key. The name is recorded as the actor in the audit log and on the runs the key
         * starts; the key itself is never logged or stored.
         *
         * @param role READ (GET requests only), OPERATE (also start, cancel, resume, replay, pause) or
         *             ADMIN (also reload definitions and read the audit log)
         */
        public record NamedKey(String name, String role, String key) {

            public NamedKey {
                if (name == null || !name.matches("[A-Za-z0-9_.-]{1,100}")) {
                    throw new IllegalArgumentException("job-system.security.keys: a name must be 1 to 100 letters,"
                            + " digits, '.', '_' or '-'");
                }
                if (role == null || !java.util.Set.of("READ", "OPERATE", "ADMIN").contains(role.trim().toUpperCase())) {
                    throw new IllegalArgumentException("job-system.security.keys: key '" + name
                            + "' needs a role of READ, OPERATE or ADMIN");
                }
                role = role.trim().toUpperCase();
                if (key == null || key.isBlank()) {
                    throw new IllegalArgumentException("job-system.security.keys: key '" + name + "' has no key");
                }
                key = key.trim();
            }

            @Override
            public String toString() {
                return "NamedKey[name=" + name + ", role=" + role + "]"; // never the key
            }
        }
    }

    /**
     * Notifications about runs.
     *
     * @param from            sender address of notification emails (env JOB_MAIL_FROM)
     * @param publicUrl       where this application is reached, for links to runs in webhooks
     *                        (env JOB_PUBLIC_URL); blank sends paths such as /api/runs/7
     * @param webhookTimeout  how long a webhook request may take, connecting included
     * @param webhookAttempts attempts per webhook request, the first included
     */
    public record Notification(@DefaultValue("job-system@localhost") String from,
                               @DefaultValue("") String publicUrl,
                               @DefaultValue("10s") Duration webhookTimeout,
                               @DefaultValue("3") int webhookAttempts) {

        @ConstructorBinding
        public Notification {
            if (webhookAttempts < 1) {
                throw new IllegalArgumentException("job-system.notification.webhook-attempts must be at least 1");
            }
        }

        public Notification(String from) {
            this(from, "", Duration.ofSeconds(10), 3);
        }
    }

    /**
     * The circuit breaker of each source connection: once enough page reads fail, reads from that
     * connection fail at once, for every job, until {@code waitInOpenState} has passed. A connection
     * can override these in connections.json ({@code "circuitBreaker": {...}}).
     *
     * @param failureRateThreshold percentage of failed reads that opens the breaker
     * @param minimumCalls         reads needed before the rate counts
     * @param slidingWindowSize    how many recent reads the rate is taken over
     */
    public record CircuitBreakerSettings(@DefaultValue("true") boolean enabled,
                                         @DefaultValue("50") int failureRateThreshold,
                                         @DefaultValue("10") int minimumCalls,
                                         @DefaultValue("20") int slidingWindowSize,
                                         @DefaultValue("60s") Duration waitInOpenState) {
    }

    /** @param enabled whether jobs with a schedule are started by cron */
    public record Scheduling(@DefaultValue("true") boolean enabled) {
    }

    /**
     * Where pipeline job definitions are read from: a classpath: or file: folder holding
     * connections.json, templates.json, job_types.json, jobs/*.json and environments/&lt;env&gt;.json.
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
