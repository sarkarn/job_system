package com.nns.job.system.definition;

import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.NotificationSettings;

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
 *   "notification": {"on": ["FAILED"], "to": ["owners@example.com"]}
 * }
 * </pre>
 *
 * @param factory the name of the {@link com.nns.job.system.core.TaskFactory} bean that makes its tasks
 */
public record JavaJobDefinition(String jobName, String description, Boolean enabled, String factory,
                                JobSchedule schedule, NotificationSettings notification) {

    public JavaJobDefinition {
        JobDefinition.checkName(jobName);
        if (factory == null || factory.isBlank()) {
            throw new IllegalArgumentException("factory is required");
        }
        enabled = enabled == null || enabled;
    }
}
