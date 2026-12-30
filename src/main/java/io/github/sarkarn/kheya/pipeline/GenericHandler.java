package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.connector.LoadResult;
import io.github.sarkarn.kheya.connector.Page;

import java.util.List;
import java.util.Map;

/**
 * The extract / transform / load steps of a pipeline job. Every job uses this class unless its
 * definition names a {@code handler}: a bean that extends GenericHandler and overrides the steps
 * it needs to change. Call {@code super} for the rest, so the job keeps paging, retries, rate
 * limiting and counting. Handlers are shared by all runs, so keep per-run state in the context,
 * not in fields.
 *
 * <p>Levels of customisation, from least to most code:
 * <ol>
 *   <li>Config only: mapping, transforms, required fields.</li>
 *   <li>{@code transform.hook}: a RecordHook bean for per-record logic.</li>
 *   <li>{@code handler}: a GenericHandler bean that overrides extract, transform or load.</li>
 * </ol>
 */
public class GenericHandler {

    /** Reads one page from the source. Retried on retryable errors. */
    public Page extract(PipelineContext context, Object cursor) throws Exception {
        return context.reader().read(cursor, context.pageSize());
    }

    /**
     * Turns one source record into a row. Return {@code null} to skip the record; throw
     * RecordRejectedException to count it as failed.
     */
    public Map<String, Object> transform(PipelineContext context, Map<String, Object> record) {
        return context.transformer().apply(record);
    }

    /**
     * Writes one batch of rows. Retried on retryable errors, so it must be safe to repeat. Not
     * called in a dry run, where {@code context.writer()} is {@code null}.
     */
    public LoadResult load(PipelineContext context, List<Map<String, Object>> rows) throws Exception {
        return context.writer().write(rows);
    }
}
