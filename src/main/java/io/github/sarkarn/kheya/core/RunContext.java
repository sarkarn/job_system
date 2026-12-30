package io.github.sarkarn.kheya.core;

/**
 * What a job's tasks are created for: one run of the job.
 *
 * @param scheduledFor the schedule slot the run is for (scheduled and catch-up runs); {@code null}
 *                     otherwise. A late run can use it to process the period it was meant for.
 * @param outputs      the run's outputs, which its tasks set with {@link #output}
 */
public record RunContext(Long jobInstanceId, String jobName, RunOptions options, java.time.Instant scheduledFor,
                         RunOutputs outputs) {

    public RunContext {
        outputs = outputs == null ? new RunOutputs() : outputs;
    }

    public RunContext(Long jobInstanceId, String jobName, RunOptions options, java.time.Instant scheduledFor) {
        this(jobInstanceId, jobName, options, scheduledFor, null);
    }

    public RunContext(Long jobInstanceId, String jobName, RunOptions options) {
        this(jobInstanceId, jobName, options, null, null);
    }

    /** The run's parameters, defaults included; empty for a job that declares none. */
    public java.util.Map<String, Object> parameters() {
        return options == null || options.parameters() == null ? java.util.Map.of() : options.parameters();
    }

    /** One parameter's value: a String, Long, BigDecimal, Boolean, or a date or timestamp as ISO-8601 text. */
    public Object parameter(String name) {
        return parameters().get(name);
    }

    /**
     * Sets one of the run's outputs, such as {@code output("rowCount", n)}: a small result shown with
     * the run and passed on by chains as {@code {{upstream.rowCount}}}. See {@link RunOutputs}.
     */
    public void output(String key, Object value) {
        outputs.put(key, value);
    }
}
