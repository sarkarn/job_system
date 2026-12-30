package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.core.JobParameters;
import io.github.sarkarn.kheya.core.JobSchedule;
import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.core.RunPolicy;

import java.util.List;
import java.util.Map;

/**
 * A job written in Java, as defined in its file (after environment overrides):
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
 * @param factory    the name of the {@link io.github.sarkarn.kheya.core.TaskFactory} bean that makes its tasks
 * @param group      optional; the job's group in groups.json
 * @param parameters optional; what a run can be told, read from {@link io.github.sarkarn.kheya.core.RunContext#parameters()}
 */
public record JavaJobDefinition(String jobName, String description, Boolean enabled, String factory,
                                JobSchedule schedule, NotificationSettings notification,
                                Integer timeoutMinutes, String onOverlap, Integer queueLimit,
                                List<Object> onSuccess, List<Object> onPartial, List<Object> onFailure,
                                String group, Map<String, Object> parameters) {

    public JavaJobDefinition(String jobName, String description, Boolean enabled, String factory,
                             JobSchedule schedule, NotificationSettings notification) {
        this(jobName, description, enabled, factory, schedule, notification, null, null, null, null, null, null,
                null, null);
    }

    public JobParameters jobParameters() {
        return RunFields.parameters(parameters);
    }

    public JavaJobDefinition {
        JobDefinition.checkName(jobName);
        if (factory == null || factory.isBlank()) {
            throw new IllegalArgumentException("factory is required");
        }
        enabled = enabled == null || enabled;
        RunPolicy.of(timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure);
        RunFields.check(schedule, RunFields.parameters(parameters));
    }

    public RunPolicy runPolicy() {
        return RunPolicy.of(timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure);
    }
}
