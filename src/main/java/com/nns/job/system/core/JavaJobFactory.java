package com.nns.job.system.core;

import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.definition.DefinitionMasker;
import com.nns.job.system.definition.JavaJobDefinition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A job written in Java: its settings from its definition file, its tasks from a {@link TaskFactory} bean. */
public final class JavaJobFactory implements JobFactory {

    public static final String JOB_TYPE = "JAVA";

    private final JavaJobDefinition definition;
    private final TaskFactory tasks;

    public JavaJobFactory(JavaJobDefinition definition, TaskFactory tasks) {
        this.definition = definition;
        this.tasks = tasks;
    }

    @Override
    public String jobName() {
        return definition.jobName();
    }

    @Override
    public String jobType() {
        return JOB_TYPE;
    }

    @Override
    public String description() {
        return definition.description();
    }

    @Override
    public boolean enabled() {
        return definition.enabled();
    }

    @Override
    public JobSchedule schedule() {
        return definition.schedule();
    }

    @Override
    public NotificationSettings notification() {
        return definition.notification();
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
        shown.put("factory", definition.factory());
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
