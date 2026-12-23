package com.nns.job.system.definition;

import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.NotificationSettings;

import java.util.List;
import java.util.regex.Pattern;

/**
 * A pipeline job, as written in YAML after templates and environment overrides are merged in.
 *
 * @param jobCode     unique code; used in the API path and stored in JOB.CODE
 * @param enabled     a disabled job is loaded but cannot be run (default true)
 * @param jobType     optional; worked out from the connection types when left out
 * @param templates   templates to apply instead of the job type's default template
 * @param incremental optional; read only records changed since the last run
 * @param handler     name of a GenericHandler bean that replaces the default extract/transform/load
 * @param schedule     optional; when the job runs by itself, and in which environments
 * @param notification optional; who is told about the job's runs
 */
public record JobDefinition(String jobCode, String description, Boolean enabled, String jobType,
                            List<String> templates, EndpointDefinition source, EndpointDefinition destination,
                            TransformDefinition transform, Incremental incremental, ErrorHandling errorHandling,
                            Tracking tracking, Performance performance, String handler,
                            JobSchedule schedule, NotificationSettings notification) {

    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{1,100}");

    public JobDefinition {
        if (jobCode == null || !CODE.matcher(jobCode).matches()) {
            throw new IllegalArgumentException("jobCode is required and may only contain letters, digits, '_' and '-'"
                    + " (at most 100)");
        }
        if (source == null) {
            throw new IllegalArgumentException("source is required");
        }
        if (destination == null) {
            throw new IllegalArgumentException("destination is required");
        }
        enabled = enabled == null || enabled;
        templates = templates == null ? null : List.copyOf(templates);
        transform = transform == null ? TransformDefinition.passThrough() : transform;
        performance = performance == null ? Performance.defaults() : performance;
        errorHandling = errorHandling == null ? ErrorHandling.defaults() : errorHandling;
        tracking = tracking == null ? Tracking.defaults() : tracking;
    }
}
