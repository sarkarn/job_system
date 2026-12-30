package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.connector.DestinationWriter;
import io.github.sarkarn.kheya.connector.LoadResult;
import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.connector.Watermark;
import io.github.sarkarn.kheya.connector.WatermarkType;
import io.github.sarkarn.kheya.core.JobTaskResult;
import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.breaker.CircuitBreakers;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.sarkarn.kheya.core.error.RecordRejectedException;
import io.github.sarkarn.kheya.core.ratelimit.RateLimiter;
import io.github.sarkarn.kheya.core.retry.Retrier;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import io.github.sarkarn.kheya.definition.ErrorHandling;
import io.github.sarkarn.kheya.definition.Incremental;
import io.github.sarkarn.kheya.definition.Performance;
import io.github.sarkarn.kheya.definition.ResolvedJob;
import io.github.sarkarn.kheya.definition.Tracking;
import io.github.sarkarn.kheya.pipeline.WriteLogEntry.Scope;
import io.github.sarkarn.kheya.pipeline.WriteLogEntry.Stage;
import io.github.sarkarn.kheya.pipeline.WriteLogEntry.Status;
import io.github.sarkarn.kheya.util.MapPaths;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.Map;

/**
 * The one task of a pipeline job: reads the source page by page, transforms each record and
 * writes the rows in batches, until the source has no more pages.
 *
 * <ul>
 *   <li>Each page read and each batch write is retried on its own (performance.maxAttempts and
 *       backoffSeconds), and page reads are rate limited per source connection.</li>
 *   <li>A record rejected by the transform or refused by the destination is counted as failed and
 *       written to the write log; the run carries on (unless errorHandling says otherwise) and ends
 *       PARTIAL.</li>
 *   <li>An incremental job reads from the last run's watermark and reports the new one; see
 *       {@link ErrorHandling} for how failed records hold it back.</li>
 *   <li>After each page the progress is saved as a {@link Checkpoint}, so a failed run can be
 *       resumed from the next page.</li>
 *   <li>A dry run reads and transforms but does not open the destination, write the log, save
 *       checkpoints or move the watermark. "Loaded" then counts the rows that would have been written.</li>
 * </ul>
 */
@Slf4j
public class PipelineTask extends Task {

    private final ResolvedJob job;
    private final RecordTransformer transformer;
    private final GenericHandler handler;
    private final PipelineServices services;
    private final RunContext run;

    public PipelineTask(ResolvedJob job, RecordTransformer transformer, GenericHandler handler,
                        PipelineServices services, RunContext run) {
        super(null);
        this.job = job;
        this.transformer = transformer;
        this.handler = handler;
        this.services = services;
        this.run = run;
    }

    /** A run's counters and watermark state. */
    private static final class Progress {
        Object cursor;
        int pages;
        long read;
        long loaded;
        long failed;
        long skipped;
        long withoutWatermark;
        String startWatermark;
        String maxWatermark;

        Checkpoint checkpoint() {
            return new Checkpoint(cursor, pages, read, loaded, failed, skipped, startWatermark, maxWatermark);
        }
    }

    @Override
    public JobTaskResult execute() throws Exception {
        String code = job.jobName();
        RunOptions options = run.options();
        Performance performance = job.definition().performance();
        Long replayOf = options.replayOf();
        // A replay processes records an earlier run already read: it never moves the watermark.
        Incremental incremental = replayOf != null ? null : job.definition().incremental();
        PipelineTracker tracker = options.dryRun() ? PipelineTracker.readOnly(services.tracker()) : services.tracker();
        Retrier retrier = new Retrier(performance.retryPolicy(), services.sleeper(),
                error -> services.retrying().accept(job.jobName(), error));
        RateLimiter limiter = performance.rateLimitPerMinute() == null ? null
                : services.rateLimiters().forKey(job.source().connection().name(), performance.rateLimitPerMinute());
        // A replay reads the write log, not the source: the source's breaker has no say.
        CircuitBreaker breaker = replayOf != null ? null
                : services.breakers().forConnection(job.source().connection().name(), job.source().connection().circuitBreaker());

        Progress progress = start(tracker, incremental);
        Watermark watermark = incremental == null ? null
                : new Watermark(incremental.field(), incremental.watermarkType(), progress.startWatermark);
        log.info("{}: {}{}{}", code, options.dryRun() ? "dry run, " : "",
                replayOf != null ? "replaying the failed records of run " + replayOf
                        : options.resumeFrom() != null ? "resuming run " + options.resumeFrom().runId() + " at page " + (progress.pages + 1)
                        : "starting",
                watermark != null ? ", watermark " + watermark.value() : "");

        try (SourceReader reader = replayOf != null ? new ReplayReader(tracker, replayOf)
                : retrier.call(code + ": open source",
                () -> job.source().open(services.secrets().resolve(job.source().connection().config()), watermark));
             DestinationWriter writer = options.dryRun() ? null : retrier.call(code + ": open destination",
                     () -> job.destination().open(services.secrets().resolve(job.destination().connection().config())))) {

            PipelineContext context = new PipelineContext(job, reader, writer, transformer);
            while (true) {
                if (Thread.currentThread().isInterrupted()) {
                    // Cancelled: stop between pages, after the last page's checkpoint was saved.
                    throw new CancellationException("Stopped after " + progress.pages + " page(s)");
                }
                int pageNo = progress.pages + 1;
                Object pageCursor = progress.cursor;
                Page page = retrier.call(code + ": read page " + pageNo, () -> {
                    if (limiter != null) {
                        limiter.acquire();
                    }
                    // A replay reads the write log, whatever the job's handler reads.
                    return replayOf != null ? reader.read(pageCursor, context.pageSize())
                            : CircuitBreakers.call(breaker, () -> handler.extract(context, pageCursor));
                });
                progress.pages++;
                progress.read += page.records().size();

                List<WriteLogEntry> entries = new ArrayList<>();
                try {
                    processPage(context, retrier, page, pageNo, progress, entries, options.dryRun());
                } catch (Exception | Error ex) {
                    // Log what the page did before it failed, without hiding why it failed.
                    try {
                        tracker.logWrites(entries);
                    } catch (RuntimeException logFailure) {
                        ex.addSuppressed(logFailure);
                    }
                    throw ex;
                }
                tracker.logWrites(entries);

                progress.cursor = page.nextCursor();
                if (page.progress() != null) {
                    progress(page.progress(), page.progressMessage());
                }
                saveCheckpoint(tracker, progress);
                if (progress.cursor == null) {
                    if (reader instanceof ReplayReader replay && replay.unreadable() > 0) {
                        progress.failed += replay.unreadable();
                    }
                    break;
                }
                if (progress.pages >= performance.maxPages()) {
                    throw new NonRetryableException("Stopped after performance.maxPages=" + performance.maxPages()
                            + " pages; the source still had data. Pages of a resumed run count from the start,"
                            + " so raise maxPages before resuming");
                }
            }
        } finally {
            // A failed run shows how far it got.
            if (getJobTaskInstance() != null) {
                getJobTaskInstance().setRecordsRead(progress.read);
                getJobTaskInstance().setRecordsLoaded(progress.loaded);
                getJobTaskInstance().setRecordsFailed(progress.failed);
                getJobTaskInstance().setPages(progress.pages);
            }
        }

        String newWatermark = options.dryRun() ? null : newWatermark(incremental, progress);
        if (progress.withoutWatermark > 0) {
            log.warn("{}: {} record(s) had no usable '{}' value; they do not move the watermark", code,
                    progress.withoutWatermark, incremental.field());
        }
        log.info("{}: {} page(s), read {}, {} {}, failed {}, skipped {}{}", code, progress.pages, progress.read,
                options.dryRun() ? "would load" : "loaded", progress.loaded, progress.failed, progress.skipped,
                incremental == null ? "" : ", watermark " + progress.startWatermark + " -> "
                        + (newWatermark == null ? "unchanged (dry run)" : newWatermark));
        output("recordsRead", progress.read);
        output("recordsLoaded", progress.loaded);
        output("recordsFailed", progress.failed);
        output("pages", progress.pages);
        if (newWatermark != null) {
            output("watermark", newWatermark);
        }
        return new JobTaskResult(progress.read, progress.loaded, progress.failed, progress.pages, newWatermark);
    }

    private Progress start(PipelineTracker tracker, Incremental incremental) {
        RunOptions options = run.options();
        Progress progress = new Progress();
        String checkpoint = options.resumeFrom() == null ? null : options.resumeFrom().checkpoint();
        if (checkpoint != null) {
            Checkpoint saved = Checkpoint.fromJson(checkpoint);
            progress.cursor = saved.cursor();
            progress.pages = saved.pages();
            progress.read = saved.read();
            progress.loaded = saved.loaded();
            progress.failed = saved.failed();
            progress.skipped = saved.skipped();
            progress.startWatermark = saved.startWatermark();
            progress.maxWatermark = saved.maxWatermark();
            if (saved.cursor() == null) {
                throw new NonRetryableException("Run " + options.resumeFrom().runId()
                        + " had already read its last page; there is nothing to resume");
            }
            // Save it at once, so that if this run fails before its first page it can be resumed from here too.
            saveCheckpoint(tracker, progress);
        } else if (incremental != null) {
            progress.startWatermark = options.watermark() != null ? options.watermark()
                    : tracker.lastWatermark(job.jobName()).orElse(incremental.initial());
        }
        return progress;
    }

    private void processPage(PipelineContext context, Retrier retrier, Page page, int pageNo, Progress progress,
                             List<WriteLogEntry> entries, boolean dryRun) throws Exception {
        Tracking tracking = job.definition().tracking();
        List<Map<String, Object>> rows = new ArrayList<>(page.records().size());
        List<Map<String, Object>> sources = new ArrayList<>(page.records().size());
        for (Map<String, Object> record : page.records()) {
            Map<String, Object> row;
            try {
                row = handler.transform(context, record);
            } catch (RecordRejectedException ex) {
                progress.failed++;
                entries.add(entry(pageNo, Scope.RECORD, Stage.TRANSFORM, Status.FAILED, ex.getRecordKey(), 1,
                        ex.getMessage(), record));
                log.warn("{}: record {} rejected on page {}: {}", job.jobName(), ex.getRecordKey(), pageNo, ex.getMessage());
                checkFailures(progress, pageNo);
                continue;
            }
            if (row == null) {
                progress.skipped++;
                handled(record, progress);
            } else {
                rows.add(row);
                sources.add(record);
            }
        }

        if (dryRun) {
            progress.loaded += rows.size();
            sources.forEach(source -> handled(source, progress));
            return;
        }
        int batchSize = job.definition().performance().loadBatchSize();
        for (int from = 0; from < rows.size(); from += batchSize) {
            int to = Math.min(rows.size(), from + batchSize);
            List<Map<String, Object>> batch = rows.subList(from, to);
            LoadResult result = retrier.call(job.jobName() + ": write page " + pageNo,
                    () -> handler.load(context, batch));
            progress.loaded += result.loaded();
            for (int i = 0; i < batch.size(); i++) {
                Map<String, Object> source = sources.get(from + i);
                String failure = result.failures().get(i);
                if (failure != null) {
                    progress.failed++;
                    entries.add(entry(pageNo, Scope.RECORD, Stage.LOAD, Status.FAILED, transformer.recordKey(source), 1,
                            failure, source));
                    log.warn("{}: record {} refused on page {}: {}", job.jobName(), transformer.recordKey(source),
                            pageNo, failure);
                } else {
                    handled(source, progress);
                    if (tracking.writeLogScope().equals(Tracking.RECORD)) {
                        entries.add(entry(pageNo, Scope.RECORD, Stage.LOAD, Status.SUCCEEDED,
                                transformer.recordKey(source), 1, null, source));
                    }
                }
            }
            if (tracking.writeLogScope().equals(Tracking.BATCH) && result.loaded() > 0) {
                entries.add(entry(pageNo, Scope.BATCH, Stage.LOAD, Status.SUCCEEDED, null, (int) result.loaded(),
                        null, null));
            }
            checkFailures(progress, pageNo);
        }
    }

    /** Stops the run if errorHandling says so. Called after each record or batch that may have failed. */
    private void checkFailures(Progress progress, int pageNo) {
        ErrorHandling errors = job.definition().errorHandling();
        long failed = progress.failed;
        if (failed > 0 && errors.failFast()) {
            throw new NonRetryableException("A record failed on page " + pageNo
                    + " and errorHandling.strategy is fail_fast");
        }
        if (errors.maxFailedRecords() != null && failed > errors.maxFailedRecords()) {
            throw new NonRetryableException(failed + " records failed, more than errorHandling.maxFailedRecords="
                    + errors.maxFailedRecords());
        }
    }

    /** A record was loaded (or skipped on purpose): it may move the watermark. */
    private void handled(Map<String, Object> source, Progress progress) {
        Incremental incremental = job.definition().incremental();
        if (incremental == null) {
            return;
        }
        WatermarkType type = incremental.watermarkType();
        String value = type.text(MapPaths.get(source, incremental.field()));
        if (value == null) {
            progress.withoutWatermark++;
        } else {
            progress.maxWatermark = type.max(progress.maxWatermark, value);
        }
    }

    private String newWatermark(Incremental incremental, Progress progress) {
        if (incremental == null) {
            return null;
        }
        if (progress.failed > 0 && job.definition().errorHandling().holdOnFailure()) {
            return progress.startWatermark;
        }
        return incremental.watermarkType().max(progress.startWatermark, progress.maxWatermark);
    }

    private void saveCheckpoint(PipelineTracker tracker, Progress progress) {
        String json = progress.checkpoint().toJson();
        if (json.length() > 4000) {
            log.warn("{}: checkpoint is too long to save ({} characters); a failed run will resume from its last"
                    + " saved page", job.jobName(), json.length());
            json = null;
        }
        if (json != null) {
            tracker.checkpoint(getJobTaskInstance(), json, progress.read, progress.loaded, progress.failed, progress.pages);
        }
    }

    private WriteLogEntry entry(int pageNo, Scope scope, Stage stage, Status status, String recordKey, int count,
                                String error, Map<String, Object> source) {
        String payload = null;
        if (source != null && job.definition().tracking().logPayloads()) {
            try {
                payload = ConfigMapper.mapper().writeValueAsString(source);
            } catch (RuntimeException ex) {
                payload = String.valueOf(source);
            }
        }
        Long taskInstanceId = getJobTaskInstance() == null ? null : getJobTaskInstance().getId();
        return new WriteLogEntry(run.jobInstanceId(), taskInstanceId, pageNo, scope, stage, status, recordKey, count,
                error, payload, Instant.now());
    }
}
