package com.nns.job.system.pipeline;

import com.nns.job.system.connector.DestinationWriter;
import com.nns.job.system.connector.LoadResult;
import com.nns.job.system.connector.Page;
import com.nns.job.system.connector.SourceReader;
import com.nns.job.system.core.JobTaskResult;
import com.nns.job.system.core.Task;
import com.nns.job.system.core.error.NonRetryableException;
import com.nns.job.system.core.error.RecordRejectedException;
import com.nns.job.system.core.ratelimit.RateLimiter;
import com.nns.job.system.core.retry.Retrier;
import com.nns.job.system.definition.Performance;
import com.nns.job.system.definition.ResolvedJob;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The one task of a pipeline job: reads the source page by page, transforms each record and
 * writes the rows in batches, until the source has no more pages.
 *
 * <p>Each page read and each batch write is retried on its own (performance.maxAttempts and
 * backoffSeconds), and page reads are rate limited per source connection. A rejected record is
 * counted as failed and the run carries on; the run then ends PARTIAL.
 */
@Slf4j
public class PipelineTask extends Task {

    private final ResolvedJob job;
    private final RecordTransformer transformer;
    private final GenericHandler handler;
    private final PipelineServices services;

    public PipelineTask(ResolvedJob job, RecordTransformer transformer, GenericHandler handler,
                        PipelineServices services) {
        super(null);
        this.job = job;
        this.transformer = transformer;
        this.handler = handler;
        this.services = services;
    }

    @Override
    public JobTaskResult execute() throws Exception {
        String code = job.jobCode();
        Performance performance = job.definition().performance();
        Retrier retrier = new Retrier(performance.retryPolicy(), services.sleeper());
        RateLimiter limiter = performance.rateLimitPerMinute() == null ? null
                : services.rateLimiters().forKey(job.source().connection().name(), performance.rateLimitPerMinute());

        long read = 0;
        long loaded = 0;
        long failed = 0;
        long skipped = 0;
        int pages = 0;

        try (SourceReader reader = retrier.call(code + ": open source",
                () -> job.source().open(services.secrets().resolve(job.source().connection().config())));
             DestinationWriter writer = retrier.call(code + ": open destination",
                     () -> job.destination().open(services.secrets().resolve(job.destination().connection().config())))) {

            PipelineContext context = new PipelineContext(job, reader, writer, transformer);
            Object cursor = null;
            while (true) {
                int pageNo = pages + 1;
                Object pageCursor = cursor;
                Page page = retrier.call(code + ": read page " + pageNo, () -> {
                    if (limiter != null) {
                        limiter.acquire();
                    }
                    return handler.extract(context, pageCursor);
                });
                pages++;
                read += page.records().size();

                List<Map<String, Object>> rows = new ArrayList<>(page.records().size());
                for (Map<String, Object> record : page.records()) {
                    try {
                        Map<String, Object> row = handler.transform(context, record);
                        if (row == null) {
                            skipped++;
                        } else {
                            rows.add(row);
                        }
                    } catch (RecordRejectedException ex) {
                        failed++;
                        log.warn("{}: record {} rejected on page {}: {}", code, ex.getRecordKey(), pageNo, ex.getMessage());
                    }
                }

                for (int from = 0; from < rows.size(); from += performance.loadBatchSize()) {
                    List<Map<String, Object>> batch = rows.subList(from, Math.min(rows.size(), from + performance.loadBatchSize()));
                    LoadResult result = retrier.call(code + ": write page " + pageNo, () -> handler.load(context, batch));
                    loaded += result.loaded();
                }

                cursor = page.nextCursor();
                if (cursor == null) {
                    break;
                }
                if (pages >= performance.maxPages()) {
                    throw new NonRetryableException("Stopped after performance.maxPages=" + performance.maxPages()
                            + " pages; the source still had data");
                }
            }
        }

        log.info("{}: {} page(s), read {}, loaded {}, failed {}, skipped {}", code, pages, read, loaded, failed, skipped);
        return new JobTaskResult(read, loaded, failed, pages);
    }
}
