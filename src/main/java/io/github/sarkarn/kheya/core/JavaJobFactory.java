package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.definition.DefinitionMasker;
import io.github.sarkarn.kheya.definition.JavaJobDefinition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A job that is not a pipeline: its settings from its definition file, its tasks from a
 * {@link TaskFactory}: a bean for a job written in Java, or the one Kheya makes for an HTTP call or
 * SQL statement job. Its type is JAVA, HTTP_CALL or SQL.
 */
public final class JavaJobFactory implements JobFactory {

    public static final String JOB_TYPE = "JAVA";

    private final JavaJobDefinition definition;
    private final TaskFactory tasks;
    private final JobGroup group;
    private final JobParameters parameters;

    public JavaJobFactory(JavaJobDefinition definition, TaskFactory tasks) {
        this(definition, tasks, null);
    }

    /** @param group the group the definition names; null for none */
    public JavaJobFactory(JavaJobDefinition definition, TaskFactory tasks, JobGroup group) {
        this.definition = definition;
        this.tasks = tasks;
        this.group = group;
        this.parameters = definition.jobParameters();
    }

    @Override
    public JobGroup group() {
        return group;
    }

    @Override
    public JobParameters parameters() {
        return parameters;
    }

    @Override
    public String jobName() {
        return definition.jobName();
    }

    @Override
    public String jobType() {
        return definition.kind();
    }

    @Override
    public String description() {
        return definition.description();
    }

    @Override
    public boolean enabled() {
        return definition.enabled() && (group == null || group.enabled());
    }

    @Override
    public JobSchedule schedule() {
        return definition.schedule();
    }

    @Override
    public NotificationSettings notification() {
        return definition.notification() != null || group == null ? definition.notification() : group.notification();
    }

    @Override
    public RunPolicy runPolicy() {
        return definition.runPolicy();
    }

    /** The definition as written (merged with environment overrides), with webhook credentials masked. */
    @Override
    public Map<String, Object> describe() {
        Map<String, Object> shown = new LinkedHashMap<>();
        shown.put("jobName", definition.jobName());
        if (definition.description() != null) {
            shown.put("description", definition.description());
        }
        shown.put("enabled", definition.enabled());
        putIfSet(shown, "factory", definition.factory());
        putIfSet(shown, "call", definition.call() == null ? null : DefinitionMasker.maskObject(definition.call()));
        putIfSet(shown, "sql", definition.sql());
        if (definition.call() != null || definition.sql() != null) {
            // Only the settings a call or statement uses; the paging ones do not apply.
            Map<String, Object> performance = new LinkedHashMap<>();
            performance.put("maxAttempts", definition.performance().maxAttempts());
            performance.put("backoffSeconds", definition.performance().backoffSeconds());
            performance.put("jitter", definition.performance().jitter());
            performance.put("maxDelaySeconds", definition.performance().maxDelaySeconds());
            putIfSet(performance, "rateLimitPerMinute", definition.performance().rateLimitPerMinute());
            shown.put("performance", performance);
        }
        if (definition.schedule() != null) {
            shown.put("schedule", definition.schedule());
        }
        if (definition.notification() != null) {
            shown.put("notification", DefinitionMasker.maskObject(definition.notification()));
        }
        putIfSet(shown, "timeoutMinutes", definition.timeoutMinutes());
        putIfSet(shown, "onOverlap", definition.onOverlap());
        putIfSet(shown, "queueLimit", definition.queueLimit());
        putIfSet(shown, "onSuccess", definition.onSuccess());
        putIfSet(shown, "onPartial", definition.onPartial());
        putIfSet(shown, "onFailure", definition.onFailure());
        putIfSet(shown, "group", definition.group());
        putIfSet(shown, "parameters", definition.parameters());
        return shown;
    }

    private static void putIfSet(Map<String, Object> shown, String key, Object value) {
        if (value != null) {
            shown.put(key, value);
        }
    }

    @Override
    public JobInstancePreExecuteCallback preExecuteCallback() {
        return tasks.preExecuteCallback();
    }

    @Override
    public RetryPolicy retryPolicy() {
        return tasks.retryPolicy();
    }

    @Override
    public List<Task> createTasks() {
        return tasks.createTasks();
    }

    @Override
    public List<Task> createTasks(RunContext run) {
        return tasks.createTasks(run);
    }

    @Override
    public void checkOptions(RunOptions options) {
        tasks.checkOptions(jobName(), options);
    }
}
