package com.nns.job.system.runlog;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps the log lines written for a run: events at INFO and above that carry the run's id in the
 * MDC (set on the threads of a run and its tasks), from the configured loggers only. Lines are
 * numbered per run, at most {@code maxLines} each, and handed to {@link RunLogWriter} through a
 * bounded queue, so logging never waits for the database.
 */
class RunLogAppender extends AppenderBase<ILoggingEvent> {

    /** A line for the writer, with the run it belongs to. */
    record Entry(long runId, RunLogLine line) {
    }

    private static final int MAX_MESSAGE = 4000;

    private final String mdcKey;
    private final List<String> loggers;
    private final int maxLines;
    private final BlockingQueue<Entry> queue;
    private final Map<Long, AtomicInteger> written = new ConcurrentHashMap<>();
    private final Map<Long, AtomicInteger> dropped = new ConcurrentHashMap<>();
    private final AtomicInteger lost = new AtomicInteger();
    /** Runs of this application context: another context in the same JVM (tests) keeps its own. */
    private final java.util.Set<Long> runs = ConcurrentHashMap.newKeySet();
    /** Lines handed to the queue, or lost; for {@link RunLogWriter#flush}. */
    private final java.util.concurrent.atomic.AtomicLong offered = new java.util.concurrent.atomic.AtomicLong();

    RunLogAppender(String mdcKey, List<String> loggers, int maxLines, int queueCapacity) {
        this.mdcKey = mdcKey;
        this.loggers = List.copyOf(loggers);
        this.maxLines = maxLines;
        this.queue = new LinkedBlockingQueue<>(queueCapacity);
        setName("run-log");
    }

    BlockingQueue<Entry> queue() {
        return queue;
    }

    /** Lines that did not fit in the queue (the database was too slow); counted, then logged by the writer. */
    int takeLost() {
        return lost.getAndSet(0);
    }

    @Override
    protected void append(ILoggingEvent event) {
        if (!event.getLevel().isGreaterOrEqual(Level.INFO)) {
            return;
        }
        String run = event.getMDCPropertyMap().get(mdcKey);
        if (run == null || !kept(event.getLoggerName())) {
            return;
        }
        long runId;
        try {
            runId = Long.parseLong(run);
        } catch (NumberFormatException ex) {
            return;
        }
        if (!runs.contains(runId)) {
            return;
        }
        int seq = written.computeIfAbsent(runId, id -> new AtomicInteger()).incrementAndGet();
        if (seq > maxLines) {
            written.get(runId).decrementAndGet();
            dropped.computeIfAbsent(runId, id -> new AtomicInteger()).incrementAndGet();
            return;
        }
        offer(new Entry(runId, new RunLogLine(seq, Instant.ofEpochMilli(event.getTimeStamp()), event.getLevel().toString(),
                event.getLoggerName(), message(event))));
    }

    /** The run has started in this application: its lines are kept from now on. */
    void begin(long runId) {
        runs.add(runId);
    }

    long offered() {
        return offered.get();
    }

    /** The run has ended: a last line says how many lines were dropped, and its counters go. */
    void finish(long runId) {
        runs.remove(runId);
        AtomicInteger seq = written.remove(runId);
        AtomicInteger droppedLines = dropped.remove(runId);
        if (droppedLines != null && seq != null) {
            offer(new Entry(runId, new RunLogLine(seq.get() + 1, Instant.now(), "WARN", RunLogAppender.class.getName(),
                    droppedLines.get() + " more line(s) were not kept (job-system.run-log.max-lines=" + maxLines + ")")));
        }
    }

    private void offer(Entry entry) {
        offered.incrementAndGet();
        if (!queue.offer(entry)) {
            lost.incrementAndGet();
        }
    }

    private boolean kept(String logger) {
        for (String prefix : loggers) {
            if (logger.equals(prefix) || logger.startsWith(prefix + ".")) {
                return !logger.startsWith(RunLogAppender.class.getPackageName());
            }
        }
        return false;
    }

    /** The message, and the class of an exception, but not the exception's own message: it may quote data. */
    private static String message(ILoggingEvent event) {
        String message = event.getFormattedMessage();
        IThrowableProxy thrown = event.getThrowableProxy();
        if (thrown != null) {
            message = message + " [" + thrown.getClassName() + "]";
        }
        return message.length() > MAX_MESSAGE ? message.substring(0, MAX_MESSAGE) : message;
    }
}
