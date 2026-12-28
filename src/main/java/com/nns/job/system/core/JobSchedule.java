package com.nns.job.system.core;

import org.springframework.scheduling.support.CronExpression;

import java.util.List;

/**
 * When a job runs by itself.
 *
 * <pre>
 * "schedule": {
 *   "cron": "0 *&#47;30 * * * *",             Spring cron: second minute hour day month weekday, in UTC
 *   "enabled": true,                       false switches the schedule off (the job can still be started)
 *   "enabledEnvironments": ["dev", "prod"] the job runs on its schedule only here; empty means nowhere
 * }
 * </pre>
 */
public record JobSchedule(String cron, Boolean enabled, List<String> enabledEnvironments) {

    public JobSchedule(String cron, List<String> enabledEnvironments) {
        this(cron, true, enabledEnvironments);
    }

    public JobSchedule {
        enabled = enabled == null || enabled;
        if (cron == null || cron.isBlank()) {
            throw new IllegalArgumentException("schedule.cron is required");
        }
        try {
            CronExpression.parse(cron);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("schedule.cron '" + cron + "' is not valid: " + ex.getMessage(), ex);
        }
        enabledEnvironments = enabledEnvironments == null ? List.of() : List.copyOf(enabledEnvironments);
    }

    public boolean enabledIn(String environment) {
        return enabled && enabledEnvironments.contains(environment);
    }
}
