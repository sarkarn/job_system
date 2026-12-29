package com.nns.job.system.definition;

import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.NotificationSettings;
import com.nns.job.system.core.RunPolicy;

import java.util.List;

/**
 * A job written in Java, as defined in its file (after environment overrides):
 *
 * <pre>
 * {
 *   "jobName": "TestJob",
 *   "description": "Ten tasks that each log a line",
 *   "enabled": true,
 *   "factory": "testJobFactory",
 *   "schedule": {"cron": "0 0 2 * * *", "enabledEnvironments": ["dev"]},
 *   "notification": {"on": ["FAILED"], "to": ["owners@example.com"]},
 *   "timeoutMinutes": 30, "onOverlap": "queue", "onSuccess": ["NextJob"]
 * }
 * </pre>
 *
 * The run-control fields ({@code timeoutMinutes}, {@code onOverlap}, {@code queueLimit},
 * {@code onSuccess}, {@code onPartial}, {@code onFailure}) are described in {@link RunPolicy}.
 *
 * @param factory the name of the {@link com.nns.job.system.core.TaskFactory} bean that makes its tasks
 */
public record JavaJobDefinition(String jobName, String description, Boolean enabled, String factory,
                                JobSchedule schedule, NotificationSettings notification,
                                Integer timeoutMinutes, String onOverlap, Integer queueLimit,
                                List<String> onSuccess, List<String> onPartial, List<String> onFailure) {

    public JavaJobDefinition(String jobName, String description, Boolean enabled, String factory,
                             JobSchedule schedule, NotificationSettings notification) {
        this(jobName, description, enabled, factory, schedule, notification, null, null, null, null, null, null);
    }

    public JavaJobDefinition {
        JobDefinition.checkName(jobName);
        if (factory == null || factory.isBlank()) {
            throw new IllegalArgumentException("factory is required");
        }
        enabled = enabled == null || enabled;
        RunPolicy.of(timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure);
    }

    public RunPolicy runPolicy() {
        return RunPolicy.of(timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure);
    }
}
