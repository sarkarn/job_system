package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.core.ChainTarget;
import io.github.sarkarn.kheya.core.JobParameters;
import io.github.sarkarn.kheya.core.JobSchedule;
import io.github.sarkarn.kheya.core.ParameterDefinition;
import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.core.RunPolicy;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A pipeline job, as written in its JSON file after templates and environment overrides are merged in.
 *
 * @param jobName     unique name; used in the API path and stored on the job's runs
 * @param enabled     a disabled job is loaded but cannot be run (default true)
 * @param jobType     optional; worked out from the connection types when left out
 * @param templates   templates to apply instead of the job type's default template
 * @param incremental optional; read only records changed since the last run
 * @param handler     name of a GenericHandler bean that replaces the default extract/transform/load
 * @param schedule     optional; when the job runs by itself, and in which environments
 * @param notification optional; who is told about the job's runs
 * @param timeoutMinutes optional; see {@link RunPolicy}, as are onOverlap, queueLimit, onSuccess, onPartial and onFailure.
 *                     A chain entry is a job name or {"job": ..., "parameters": {...}}; see {@link ChainTarget}
 * @param group        optional; the job's group in groups.json
 * @param parameters   optional; what a run can be told, see {@link ParameterDefinition}
 */
public record JobDefinition(String jobName, String description, Boolean enabled, String jobType,
                            List<String> templates, EndpointDefinition source, EndpointDefinition destination,
                            TransformDefinition transform, Incremental incremental, ErrorHandling errorHandling,
                            Tracking tracking, Performance performance, String handler,
                            JobSchedule schedule, NotificationSettings notification,
                            Integer timeoutMinutes, String onOverlap, Integer queueLimit,
                            List<Object> onSuccess, List<Object> onPartial, List<Object> onFailure,
                            String group, Map<String, Object> parameters) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,100}");

    public JobDefinition(String jobName, String description, Boolean enabled, String jobType,
                         List<String> templates, EndpointDefinition source, EndpointDefinition destination,
                         TransformDefinition transform, Incremental incremental, ErrorHandling errorHandling,
                         Tracking tracking, Performance performance, String handler,
                         JobSchedule schedule, NotificationSettings notification) {
        this(jobName, description, enabled, jobType, templates, source, destination, transform, incremental,
                errorHandling, tracking, performance, handler, schedule, notification,
                null, null, null, null, null, null);
    }

    public JobDefinition(String jobName, String description, Boolean enabled, String jobType,
                         List<String> templates, EndpointDefinition source, EndpointDefinition destination,
                         TransformDefinition transform, Incremental incremental, ErrorHandling errorHandling,
                         Tracking tracking, Performance performance, String handler,
                         JobSchedule schedule, NotificationSettings notification,
                         Integer timeoutMinutes, String onOverlap, Integer queueLimit,
                         List<Object> onSuccess, List<Object> onPartial, List<Object> onFailure) {
        this(jobName, description, enabled, jobType, templates, source, destination, transform, incremental,
                errorHandling, tracking, performance, handler, schedule, notification,
                timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure, null, null);
    }

    public JobParameters jobParameters() {
        return RunFields.parameters(parameters);
    }

    public RunPolicy runPolicy() {
        return RunPolicy.of(timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure);
    }

    public JobDefinition {
        checkName(jobName);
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
        RunPolicy.of(timeoutMinutes, onOverlap, queueLimit, onSuccess, onPartial, onFailure);
        RunFields.check(schedule, RunFields.parameters(parameters));
    }

    static void checkName(String jobName) {
        if (jobName == null || !NAME.matcher(jobName).matches()) {
            throw new IllegalArgumentException("jobName is required and may only contain letters, digits, '_' and '-'"
                    + " (at most 100)");
        }
    }
}
