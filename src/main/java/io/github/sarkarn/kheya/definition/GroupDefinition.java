package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.core.JobGroup;
import io.github.sarkarn.kheya.core.NotificationSettings;

/**
 * A group as written in groups.json, after the environment's overrides (its {@code "groups"} key).
 *
 * <pre>
 * {"finance": {"description": "Finance loads", "enabled": true, "maxConcurrent": 2,
 *              "notification": {"to": ["finance-data@example.com"]}}}
 * </pre>
 */
public record GroupDefinition(String description, Boolean enabled, Integer maxConcurrent,
                              NotificationSettings notification) {

    public JobGroup toGroup(String name) {
        return new JobGroup(name, description, enabled == null || enabled, maxConcurrent, notification);
    }
}
