package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.core.JobParameters;
import io.github.sarkarn.kheya.core.JobSchedule;
import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.core.RunPolicy;

import java.util.List;
import java.util.Map;

/**
 * A job that is not a pipeline, as defined in its file (after environment overrides): a job written
 * in Java ({@code factory}), an HTTP call ({@code call}) or a SQL statement ({@code sql}). It has
 * exactly one of the three.
 *
 * <pre>
 * {
 *   "jobName": "HelloJob",
 *   "description": "Ten tasks that each log a line",
 *   "enabled": true,
 *   "factory": "helloJobFactory",
 *   "schedule": {"cron": "0 0 2 * * *", "enabledEnvironments": ["dev"]},
 *   "notification": {"on": ["FAILED"], "to": ["owners@example.com"]},
 *   "timeoutMinutes": 30, "onOverlap": "queue", "onSuccess": ["NextJob"]
 * }
 * </pre>
 *
 * The run-control fields ({@code timeoutMinutes}, {@code onOverlap}, {@code queueLimit},
 * {@code onSuccess}, {@code onPartial}, {@code onFailure}) are described in {@link RunPolicy}.
 *
 * @param factory     the name of the {@link io.github.sarkarn.kheya.core.TaskFactory} bean that makes its tasks
 * @param call        an HTTP call job's request; see {@link CallDefinition}
 * @param sql         a SQL statement job's statement; see {@link SqlDefinition}
 * @param performance a call or SQL job's retries and rate limit: maxAttempts, backoffSeconds, jitter,
 *                    maxDelaySeconds, rateLimitPerMinute (the paging fields do not apply)
 * @param group       optional; the job's group in groups.json
 * @param parameters  optional; what a run can be told, read from {@link io.github.sarkarn.kheya.core.RunContext#parameters()}
 */
public record JavaJobDefinition(String jobName, String description, Boolean enabled, String factory,
                                CallDefinition call, SqlDefinition sql, Performance performance,
                                JobSchedule schedule, NotificationSettings notification,
                                Integer timeoutMinutes, String onOverlap, Integer queueLimit,
                                List<Object> onSuccess, List<Object> onPartial, List<Object> onFailure,
                                String group, Map<String, Object> parameters) {

    public static final String JAVA = "JAVA";
    public static final String HTTP_CALL = "HTTP_CALL";
    public static final String SQL = "SQL";

    public JavaJobDefinition(String jobName, String description, Boolean enabled, String factory,
                             JobSchedule schedule, NotificationSettings notification) {
        this(jobName, description, enabled, factory, null, null, null, schedule, notification, null, null, null,
                null, null, null, null, null);
    }

    public JobParameters jobParameters() {
        return RunFields.parameters(parameters);
    }

    public JavaJobDefinition {
        JobDefinition.checkName(jobName);
        boolean hasFactory = factory != null && !factory.isBlank();
        int kinds = (hasFactory ? 1 : 0) + (call != null ? 1 : 0) + (sql != null ? 1 : 0);
        if (kinds != 1) {
            throw new IllegalArgumentException(kinds == 0 ? "factory, call or sql is required"
                    : "has more than one of factory, call and sql; a job is one of them");
        }
        if (performance != null && hasFactory) {
            throw new IllegalArgumentException("performance applies to call and sql jobs; a Java job's TaskFactory"
                    + " sets its retry policy");
        }
        performance = performance == null && !hasFactory ? Performance.defaults() : performance;
        enabled = enabled == null || enabled;
        RunPolicy.of(timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure);
        RunFields.check(schedule, RunFields.parameters(parameters));
    }

    /** JAVA, HTTP_CALL or SQL. */
    public String kind() {
        return call != null ? HTTP_CALL : sql != null ? SQL : JAVA;
    }

    public RunPolicy runPolicy() {
        return RunPolicy.of(timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure);
    }
}
