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
    private final String jobCode;
    private final Set<Thread> threads = ConcurrentHashMap.newKeySet();
    private final Instant startedAt = Instant.now();
    private volatile String cancelReason;

    public RunControl(Long runId, String jobCode) {
        this.runId = runId;
        this.jobCode = jobCode;
    }

    public Instant startedAt() {
        return startedAt;
    }

    public Long runId() {
        return runId;
    }

    public String jobCode() {
        return jobCode;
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
