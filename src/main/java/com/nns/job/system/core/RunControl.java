package com.nns.job.system.core;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handle on one run in progress in this application: lets it be cancelled. Cancelling
 * interrupts the run's task threads; a task stops at its next blocking call (I/O, a retry wait,
 * a rate limit) or between pages. The run then ends CANCELLED.
 */
public final class RunControl {

    private final Long runId;
    private final String jobName;
    private final Set<Thread> threads = ConcurrentHashMap.newKeySet();
    private final Instant startedAt = Instant.now();
    private final java.time.Duration timeout;
    private volatile String cancelReason;

    public RunControl(Long runId, String jobName) {
        this(runId, jobName, null);
    }

    /** @param timeout the job's own timeout ({@code timeoutMinutes}); {@code null} for job-system.runs.max-duration */
    public RunControl(Long runId, String jobName, java.time.Duration timeout) {
        this.runId = runId;
        this.jobName = jobName;
        this.timeout = timeout;
    }

    /** When this node started the run (for a queued run: when it left the queue). */
    public Instant startedAt() {
        return startedAt;
    }

    /** The job's own timeout, or {@code null} to use job-system.runs.max-duration. */
    public java.time.Duration timeout() {
        return timeout;
    }

    public Long runId() {
        return runId;
    }

    public String jobName() {
        return jobName;
    }

    /** @return false if the run was already cancelled */
    public synchronized boolean cancel(String reason) {
        if (cancelReason != null) {
            return false;
        }
        cancelReason = reason;
        threads.forEach(Thread::interrupt);
        return true;
    }

    public boolean isCancelled() {
        return cancelReason != null;
    }

    public String cancelReason() {
        return cancelReason;
    }

    /**
     * The current thread starts working for this run; it is interrupted if the run is cancelled.
     *
     * @return false if the thread already works for the run (a task the run thread runs itself
     * when the task pool is full); call {@link #exit()} only when this returned true
     */
    boolean enter() {
        if (!threads.add(Thread.currentThread())) {
            return false;
        }
        if (isCancelled()) {
            Thread.currentThread().interrupt();
        }
        return true;
    }

    /** The current thread stops working for this run. Clears an interrupt, so pooled threads start clean. */
    void exit() {
        threads.remove(Thread.currentThread());
        Thread.interrupted();
    }
}
