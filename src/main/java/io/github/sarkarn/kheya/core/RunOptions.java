package io.github.sarkarn.kheya.core;

/**
 * How to run a job this time. Jobs accept only the options they support (see
 * {@link JobFactory#checkOptions}).
 *
 * @param dryRun     read and transform but write nothing, and leave the watermark where it is
 * @param watermark  start an incremental job from this watermark instead of the last run's
 * @param resumeFrom carry on from where a failed run stopped
 * @param replayOf   instead of reading the source, process again the failed records this run logged
 * @param parameters the run's parameters: as given when it is started, then (once {@link JobRunner}
 *                   has checked them) every declared parameter with its value; null for none
 */
public record RunOptions(boolean dryRun, String watermark, ResumePoint resumeFrom, Long replayOf,
                         java.util.Map<String, Object> parameters) {

    public static final RunOptions NONE = new RunOptions(false, null, null, null, null);

    public RunOptions {
        parameters = parameters == null ? null : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(parameters));
    }

    public RunOptions(boolean dryRun, String watermark, ResumePoint resumeFrom, Long replayOf) {
        this(dryRun, watermark, resumeFrom, replayOf, null);
    }

    public RunOptions(boolean dryRun, String watermark, ResumePoint resumeFrom) {
        this(dryRun, watermark, resumeFrom, null, null);
    }

    public RunOptions withParameters(java.util.Map<String, Object> values) {
        return new RunOptions(dryRun, watermark, resumeFrom, replayOf, values);
    }

    /** A run with just these parameters. */
    public static RunOptions parameters(java.util.Map<String, Object> values) {
        return NONE.withParameters(values);
    }

    public static RunOptions resume(ResumePoint from) {
        return new RunOptions(false, null, from, null);
    }

    public static RunOptions replay(Long runId) {
        return new RunOptions(false, null, null, runId);
    }

    /** No dry run, watermark, resume or replay: parameters may be set. */
    public boolean isDefault() {
        return !dryRun && watermark == null && resumeFrom == null && replayOf == null;
    }
}
