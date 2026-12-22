package com.nns.job.system.core;

/**
 * What a task did. {@code new JobTaskResult()} means "finished, nothing to count". A task that
 * processes records reports how many it read, loaded and failed; if any failed, the task (and
 * its job) ends PARTIAL instead of SUCCEEDED.
 */
public class JobTaskResult {

    private final long recordsRead;
    private final long recordsLoaded;
    private final long recordsFailed;
    private final int pages;

    public JobTaskResult() {
        this(0, 0, 0, 0);
    }

    public JobTaskResult(long recordsRead, long recordsLoaded, long recordsFailed, int pages) {
        if (recordsRead < 0 || recordsLoaded < 0 || recordsFailed < 0 || pages < 0) {
            throw new IllegalArgumentException("Counts must not be negative: read=" + recordsRead
                    + ", loaded=" + recordsLoaded + ", failed=" + recordsFailed + ", pages=" + pages);
        }
        this.recordsRead = recordsRead;
        this.recordsLoaded = recordsLoaded;
        this.recordsFailed = recordsFailed;
        this.pages = pages;
    }

    public static JobTaskResult records(long read, long loaded, long failed) {
        return new JobTaskResult(read, loaded, failed, 0);
    }

    public long getRecordsRead() {
        return recordsRead;
    }

    public long getRecordsLoaded() {
        return recordsLoaded;
    }

    public long getRecordsFailed() {
        return recordsFailed;
    }

    public int getPages() {
        return pages;
    }

    /** SUCCEEDED, or PARTIAL if any record failed. */
    public RunStatus status() {
        return recordsFailed > 0 ? RunStatus.PARTIAL : RunStatus.SUCCEEDED;
    }
}
