package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceReader;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the failed records a run logged (JOB_WRITE_LOG payloads), in the order they failed, as
 * if they came from the source. The cursor is the id of the last write-log row read. Records
 * logged without their data are left out; a payload that is not a JSON object is skipped and counted.
 */
@Slf4j
final class ReplayReader implements SourceReader {

    /** A logged failed record: its write-log id and its source record as JSON. */
    record LoggedRecord(long id, String payload) {
    }

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final PipelineTracker tracker;
    private final Long runId;
    private long unreadable;

    ReplayReader(PipelineTracker tracker, Long runId) {
        this.tracker = tracker;
        this.runId = runId;
    }

    long unreadable() {
        return unreadable;
    }

    @Override
    public Page read(Object cursor, int pageSize) {
        long after = cursor == null ? 0 : ((Number) cursor).longValue();
        List<LoggedRecord> logged = tracker.failedRecords(runId, after, pageSize);
        List<Map<String, Object>> records = new ArrayList<>(logged.size());
        for (LoggedRecord record : logged) {
            try {
                records.add(JSON.readValue(record.payload(), new TypeReference<Map<String, Object>>() {
                }));
            } catch (RuntimeException ex) {
                unreadable++;
                log.warn("Replay of run {}: write-log row {} does not hold a JSON object; skipped", runId, record.id());
            }
        }
        Long next = logged.size() < pageSize ? null : logged.getLast().id();
        return new Page(records, next);
    }
}
