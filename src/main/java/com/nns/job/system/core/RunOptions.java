package com.nns.job.system.core;

/**
 * How to run a job this time. Jobs accept only the options they support (see
 * {@link JobFactory#checkOptions}).
 *
 * @param dryRun     read and transform but write nothing, and leave the watermark where it is
 * @param watermark  start an incremental job from this watermark instead of the last run's
 * @param resumeFrom carry on from where a failed run stopped
 * @param replayOf   instead of reading the source, process again the failed records this run logged
 */
public record RunOptions(boolean dryRun, String watermark, ResumePoint resumeFrom, Long replayOf) {

    public static final RunOptions NONE = new RunOptions(false, null, null, null);

    public RunOptions(boolean dryRun, String watermark, ResumePoint resumeFrom) {
        this(dryRun, watermark, resumeFrom, null);
    }

    public static RunOptions resume(ResumePoint from) {
        return new RunOptions(false, null, from, null);
    }

    public static RunOptions replay(Long runId) {
        return new RunOptions(false, null, null, runId);
    }

    public boolean isDefault() {
        return !dryRun && watermark == null && resumeFrom == null && replayOf == null;
    }
}
