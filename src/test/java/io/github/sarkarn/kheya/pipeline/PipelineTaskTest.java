package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.connector.DestinationBinding;
import io.github.sarkarn.kheya.connector.DestinationConnector;
import io.github.sarkarn.kheya.connector.DestinationWriter;
import io.github.sarkarn.kheya.connector.LoadResult;
import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceBinding;
import io.github.sarkarn.kheya.connector.SourceConnector;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.connector.Watermark;
import io.github.sarkarn.kheya.core.JobTaskResult;
import io.github.sarkarn.kheya.core.ResumePoint;
import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.core.ratelimit.RateLimiterRegistry;
import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import io.github.sarkarn.kheya.definition.ConnectionDefinition;
import io.github.sarkarn.kheya.definition.EndpointDefinition;
import io.github.sarkarn.kheya.definition.ErrorHandling;
import io.github.sarkarn.kheya.definition.Incremental;
import io.github.sarkarn.kheya.definition.JobDefinition;
import io.github.sarkarn.kheya.definition.Performance;
import io.github.sarkarn.kheya.definition.ResolvedJob;
import io.github.sarkarn.kheya.definition.Tracking;
import io.github.sarkarn.kheya.definition.TransformDefinition;
import io.github.sarkarn.kheya.pipeline.WriteLogEntry.Scope;
import io.github.sarkarn.kheya.pipeline.WriteLogEntry.Stage;
import io.github.sarkarn.kheya.pipeline.WriteLogEntry.Status;
import io.github.sarkarn.kheya.secret.SecretResolver;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PipelineTaskTest {

    /** A source serving fixed pages; the cursor is the index of the next page. */
    static final class FakeSource implements SourceConnector<Void> {
        final List<List<Map<String, Object>>> pages;
        final List<RuntimeException> failures = new ArrayList<>();
        final List<Object> cursorsRead = new ArrayList<>();
        Map<String, Object> openedWith;
        Watermark watermark;
        boolean closed;

        FakeSource(List<List<Map<String, Object>>> pages) {
            this.pages = pages;
        }

        @Override
        public String type() {
            return "fake";
        }

        @Override
        public Void parseOptions(Map<String, Object> options) {
            return null;
        }

        @Override
        public SourceReader open(String connectionName, Map<String, Object> config, Void options, Watermark watermark) {
            openedWith = config;
            this.watermark = watermark;
            return new SourceReader() {
                @Override
                public Page read(Object cursor, int pageSize) {
                    cursorsRead.add(cursor);
                    if (!failures.isEmpty()) {
                        throw failures.removeFirst();
                    }
                    int index = cursor == null ? 0 : ((Number) cursor).intValue();
                    return new Page(pages.get(index), index + 1 < pages.size() ? index + 1 : null);
                }

                @Override
                public void close() {
                    closed = true;
                }
            };
        }
    }

    /** A destination that refuses rows for which {@code refuse} gives a reason. */
    static final class FakeDestination implements DestinationConnector<Void> {
        final List<List<Map<String, Object>>> batches = new ArrayList<>();
        final List<RuntimeException> failures = new ArrayList<>();
        Function<Map<String, Object>, String> refuse = row -> null;
        boolean opened;
        boolean closed;

        @Override
        public String type() {
            return "fake";
        }

        @Override
        public Void parseOptions(Map<String, Object> options) {
            return null;
        }

        @Override
        public DestinationWriter open(String connectionName, Map<String, Object> config, Void options) {
            opened = true;
            return new DestinationWriter() {
                @Override
                public LoadResult write(List<Map<String, Object>> rows) {
                    if (!failures.isEmpty()) {
                        throw failures.removeFirst();
                    }
                    Map<Integer, String> refused = new HashMap<>();
                    List<Map<String, Object>> written = new ArrayList<>();
                    for (int i = 0; i < rows.size(); i++) {
                        String reason = refuse.apply(rows.get(i));
                        if (reason != null) {
                            refused.put(i, reason);
                        } else {
                            written.add(rows.get(i));
                        }
                    }
                    batches.add(written);
                    return new LoadResult(written.size(), refused);
                }

                @Override
                public void close() {
                    closed = true;
                }
            };
        }
    }

    static class InMemoryTracker implements PipelineTracker {
        final Map<String, String> watermarks = new HashMap<>();
        final List<WriteLogEntry> log = new ArrayList<>();
        final List<String> checkpoints = new ArrayList<>();

        @Override
        public Optional<String> lastWatermark(String jobName) {
            return Optional.ofNullable(watermarks.get(jobName));
        }

        @Override
        public void logWrites(List<WriteLogEntry> entries) {
            log.addAll(entries);
        }

        @Override
        public void checkpoint(JobTaskInstance task, String checkpoint, long read, long loaded, long failed, int pages) {
            checkpoints.add(checkpoint);
        }

        /** Write-log "ids" are positions in {@link #log}, from 1. */
        @Override
        public List<ReplayReader.LoggedRecord> failedRecords(Long runId, long afterId, int limit) {
            List<ReplayReader.LoggedRecord> found = new ArrayList<>();
            for (int i = (int) afterId; i < log.size() && found.size() < limit; i++) {
                WriteLogEntry entry = log.get(i);
                if (runId.equals(entry.jobInstanceId()) && entry.status() == Status.FAILED
                        && entry.scope() == Scope.RECORD && entry.payload() != null) {
                    found.add(new ReplayReader.LoggedRecord(i + 1, entry.payload()));
                }
            }
            return found;
        }
    }

    /** What a test job looks like; tests change the fields they need. */
    final class Spec {
        Performance performance = performance(null, null, null);
        TransformDefinition transform = TransformDefinition.passThrough();
        RecordHook hook;
        Map<String, Object> sourceConfig = Map.of();
        Incremental incremental;
        ErrorHandling errorHandling;
        Tracking tracking;
        RunOptions options = RunOptions.NONE;
        JobTaskInstance taskInstance;

        PipelineTask task(FakeSource source, FakeDestination destination) {
            ConnectionDefinition in = new ConnectionDefinition("in", "fake", null, sourceConfig);
            ConnectionDefinition out = new ConnectionDefinition("out", "fake", null, Map.of());
            JobDefinition definition = new JobDefinition("fake_job", null, true, null, null,
                    new EndpointDefinition("in", Map.of()), new EndpointDefinition("out", Map.of()),
                    transform, incremental, errorHandling, tracking, performance, null, null, null);
            ResolvedJob job = new ResolvedJob(definition, "FAKE", "jobs/fake.yml",
                    SourceBinding.bind(source, in, Map.of()), DestinationBinding.bind(destination, out, Map.of()));
            PipelineTask task = new PipelineTask(job, new RecordTransformer(definition.transform(), hook),
                    new GenericHandler(), services, new RunContext(7L, "fake_job", options));
            task.setJobTaskInstance(taskInstance);
            return task;
        }

        JobTaskResult run(FakeSource source, FakeDestination destination) throws Exception {
            return task(source, destination).execute();
        }
    }

    private final List<Duration> sleeps = new ArrayList<>();
    private final MockEnvironment environment = new MockEnvironment();
    private final InMemoryTracker tracker = new InMemoryTracker();
    private final PipelineServices services = new PipelineServices(
            new SecretResolver(environment), new RateLimiterRegistry(), sleeps::add, tracker);

    private static Map<String, Object> rec(int id, String name) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", id);
        record.put("name", name);
        return record;
    }

    private static Map<String, Object> rec(int id, String name, String updatedAt) {
        Map<String, Object> record = rec(id, name);
        record.put("updated_at", updatedAt);
        return record;
    }

    private static Performance performance(Integer loadBatchSize, Integer maxPages, Integer maxAttempts) {
        return new Performance(10, loadBatchSize, maxPages, maxAttempts, List.of(1.0, 2.0), 0.0, null, null);
    }

    private static Incremental updatedAt() {
        return new Incremental("updated_at", "timestamp", "2000-01-01T00:00:00Z");
    }

    // ------------------------------------------------------------------ reading, transforming, writing

    @Test
    void readsEveryPage_transforms_andWritesInBatches() throws Exception {
        FakeSource source = new FakeSource(List.of(
                List.of(rec(1, " Ann "), rec(2, "Bob"), rec(3, "Cy")),
                List.of(rec(4, "Di"))));
        FakeDestination destination = new FakeDestination();
        Spec spec = new Spec();
        spec.performance = performance(2, null, null);
        spec.transform = new TransformDefinition(
                Map.of("customer_id", "id", "customer_name", Map.of("path", "name", "transform", "strip")),
                null, null, null);

        JobTaskResult result = spec.run(source, destination);

        assertThat(result.getRecordsRead()).isEqualTo(4);
        assertThat(result.getRecordsLoaded()).isEqualTo(4);
        assertThat(result.getPages()).isEqualTo(2);
        assertThat(result.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(result.getWatermark()).isNull();
        assertThat(destination.batches).extracting(List::size).containsExactly(2, 1, 1);
        assertThat(destination.batches.getFirst().getFirst()).containsEntry("customer_id", 1).containsEntry("customer_name", "Ann");
        assertThat(source.watermark).isNull();
        assertThat(source.closed).isTrue();
        assertThat(destination.closed).isTrue();
    }

    @Test
    void rejectedAndRefusedRecords_areCounted_andLogged_andTheRunEndsPartial_whileSkipsAreNot() throws Exception {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"), rec(2, null), rec(3, "skip-me"), rec(4, "Bad"))));
        FakeDestination destination = new FakeDestination();
        destination.refuse = row -> "Bad".equals(row.get("name")) ? "value too long (SQLState 22001)" : null;
        Spec spec = new Spec();
        spec.transform = new TransformDefinition(null, List.of("name"), null, null);
        spec.hook = (row, src) -> "skip-me".equals(row.get("name")) ? null : row;

        JobTaskResult result = spec.run(source, destination);

        assertThat(result.getRecordsRead()).isEqualTo(4);
        assertThat(result.getRecordsLoaded()).isEqualTo(1);
        assertThat(result.getRecordsFailed()).isEqualTo(2);
        assertThat(result.status()).isEqualTo(RunStatus.PARTIAL);
        assertThat(tracker.log).extracting(WriteLogEntry::scope, WriteLogEntry::stage, WriteLogEntry::status,
                        WriteLogEntry::recordKey, WriteLogEntry::recordCount)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Scope.RECORD, Stage.TRANSFORM, Status.FAILED, "2", 1),
                        org.assertj.core.groups.Tuple.tuple(Scope.RECORD, Stage.LOAD, Status.FAILED, "4", 1),
                        org.assertj.core.groups.Tuple.tuple(Scope.BATCH, Stage.LOAD, Status.SUCCEEDED, null, 1));
        assertThat(tracker.log.get(1).errorMessage()).isEqualTo("value too long (SQLState 22001)");
        assertThat(tracker.log).allSatisfy(entry -> {
            assertThat(entry.jobInstanceId()).isEqualTo(7L);
            assertThat(entry.pageNo()).isEqualTo(1);
            assertThat(entry.payload()).isNull();
        });
    }

    @Test
    void writeLogScope_recordLogsEverySuccess_noneOnlyFailures_andPayloadsAreOptIn() throws Exception {
        Spec spec = new Spec();
        spec.tracking = new Tracking("record", true);
        spec.run(new FakeSource(List.of(List.of(rec(1, "Ann"), rec(2, "Bob")))), new FakeDestination());

        assertThat(tracker.log).extracting(WriteLogEntry::scope, WriteLogEntry::recordKey)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(Scope.RECORD, "1"),
                        org.assertj.core.groups.Tuple.tuple(Scope.RECORD, "2"));
        assertThat(tracker.log.getFirst().payload()).isEqualTo("{\"id\":1,\"name\":\"Ann\"}");

        tracker.log.clear();
        spec.tracking = new Tracking("none", false);
        spec.run(new FakeSource(List.of(List.of(rec(1, "Ann")))), new FakeDestination());
        assertThat(tracker.log).isEmpty();
    }

    @Test
    void aReplay_processesTheLoggedFailedRecordsAgain_withoutReadingTheSource_orMovingTheWatermark() throws Exception {
        FakeDestination destination = new FakeDestination();
        destination.refuse = row -> "Bad".equals(row.get("name")) ? "check constraint (SQLState 23514)" : null;
        Spec spec = new Spec();
        spec.transform = new TransformDefinition(null, List.of("name"), null, null);
        spec.tracking = new Tracking("none", true);
        spec.incremental = updatedAt();
        spec.run(new FakeSource(List.of(List.of(rec(1, "Ann", "2026-03-01T00:00:00Z"), rec(2, null, "2026-03-02T00:00:00Z"),
                rec(3, "Bad", "2026-03-03T00:00:00Z")))), destination);
        assertThat(tracker.log).hasSize(2);

        // The cause is fixed in the destination; the record that failed the transform still fails.
        destination.refuse = row -> null;
        destination.batches.clear();
        FakeSource source = new FakeSource(List.of());
        spec.options = RunOptions.replay(7L);
        JobTaskResult replay = spec.run(source, destination);

        assertThat(source.openedWith).isNull();
        assertThat(replay.getRecordsRead()).isEqualTo(2);
        assertThat(replay.getRecordsLoaded()).isEqualTo(1);
        assertThat(replay.getRecordsFailed()).isEqualTo(1);
        assertThat(replay.getWatermark()).isNull();
        assertThat(destination.batches).singleElement().satisfies(batch ->
                assertThat(batch).singleElement().satisfies(row -> assertThat(row).containsEntry("id", 3).containsEntry("name", "Bad")));
    }

    // ------------------------------------------------------------------ retries and limits

    @Test
    void retryableReadAndWriteErrors_areRetried_withTheConfiguredBackoff() throws Exception {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"))));
        source.failures.add(new RetryableException("HTTP 503"));
        FakeDestination destination = new FakeDestination();
        destination.failures.add(new RetryableException("deadlock", null, Duration.ofSeconds(5)));
        Spec spec = new Spec();
        spec.performance = performance(null, null, 3);

        JobTaskResult result = spec.run(source, destination);

        assertThat(result.getRecordsLoaded()).isEqualTo(1);
        assertThat(source.cursorsRead).hasSize(2);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(5));
    }

    @Test
    void nonRetryableAndUnclassifiedErrors_failAtOnce() {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"))));
        source.failures.add(new NonRetryableException("HTTP 404"));
        Spec spec = new Spec();
        spec.performance = performance(null, null, 3);

        assertThatThrownBy(() -> spec.run(source, new FakeDestination()))
                .isInstanceOf(NonRetryableException.class).hasMessage("HTTP 404");

        FakeSource buggy = new FakeSource(List.of(List.of(rec(1, "Ann"))));
        buggy.failures.add(new IllegalStateException("bug"));
        assertThatThrownBy(() -> spec.run(buggy, new FakeDestination())).isInstanceOf(IllegalStateException.class);
        assertThat(source.cursorsRead).hasSize(1);
        assertThat(buggy.cursorsRead).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void retriesStop_afterMaxAttempts() {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"))));
        for (int i = 0; i < 5; i++) {
            source.failures.add(new RetryableException("HTTP 503"));
        }
        Spec spec = new Spec();
        spec.performance = performance(null, null, 2);

        assertThatThrownBy(() -> spec.run(source, new FakeDestination())).isInstanceOf(RetryableException.class);
        assertThat(source.cursorsRead).hasSize(2);
    }

    @Test
    void stopsWithAnError_whenTheSourceHasMorePagesThanMaxPages_andRecordsHowFarItGot() {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "a")), List.of(rec(2, "b")), List.of(rec(3, "c"))));
        FakeDestination destination = new FakeDestination();
        Spec spec = new Spec();
        spec.performance = performance(null, 2, null);
        spec.taskInstance = new JobTaskInstance();

        assertThatThrownBy(() -> spec.run(source, destination))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("maxPages=2");
        assertThat(destination.batches).hasSize(2);
        assertThat(source.closed).isTrue();
        assertThat(spec.taskInstance.getRecordsLoaded()).isEqualTo(2);
        assertThat(spec.taskInstance.getPages()).isEqualTo(2);
    }

    @Test
    void failFast_stopsAtTheFirstFailedRecord() {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"), rec(2, null), rec(3, "Cy")), List.of(rec(4, "Di"))));
        FakeDestination destination = new FakeDestination();
        Spec spec = new Spec();
        spec.transform = new TransformDefinition(null, List.of("name"), null, null);
        spec.errorHandling = new ErrorHandling("fail_fast", null, null);

        assertThatThrownBy(() -> spec.run(source, destination))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("fail_fast");
        assertThat(destination.batches).isEmpty();
        assertThat(tracker.log).singleElement().satisfies(entry -> assertThat(entry.recordKey()).isEqualTo("2"));
        assertThat(tracker.checkpoints).isEmpty();
    }

    @Test
    void maxFailedRecords_failsTheRunOnceExceeded() throws Exception {
        Spec spec = new Spec();
        spec.transform = new TransformDefinition(null, List.of("name"), null, null);
        spec.errorHandling = new ErrorHandling(null, 1, null);

        JobTaskResult oneFailure = spec.run(new FakeSource(List.of(List.of(rec(1, null), rec(2, "Bob")))), new FakeDestination());
        assertThat(oneFailure.status()).isEqualTo(RunStatus.PARTIAL);

        assertThatThrownBy(() -> spec.run(new FakeSource(List.of(List.of(rec(1, null)), List.of(rec(2, null)))),
                new FakeDestination()))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("maxFailedRecords=1");
    }

    // ------------------------------------------------------------------ secrets

    @Test
    void secretsInTheConnectionConfig_areResolvedWhenTheRunOpensTheSource() throws Exception {
        environment.setProperty("secret.api_key", "s3cret");
        FakeSource source = new FakeSource(List.of(List.of()));
        Spec spec = new Spec();
        spec.sourceConfig = Map.of("auth", Map.of("value", Map.of("secret", "api_key")));

        spec.run(source, new FakeDestination());

        assertThat(source.openedWith).isEqualTo(Map.of("auth", Map.of("value", "s3cret")));
    }

    @Test
    void aMissingSecret_failsTheRunWithoutRetrying() {
        Spec spec = new Spec();
        spec.performance = performance(null, null, 3);
        spec.sourceConfig = Map.of("password", Map.of("secret", "nope"));

        assertThatThrownBy(() -> spec.run(new FakeSource(List.of(List.of())), new FakeDestination()))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("SECRET_NOPE");
        assertThat(sleeps).isEmpty();
    }

    // ------------------------------------------------------------------ watermarks

    @Test
    void incremental_firstRunStartsAtInitial_andReportsTheHighestLoadedValue() throws Exception {
        FakeSource source = new FakeSource(List.of(
                List.of(rec(1, "Ann", "2026-03-01T10:00:00Z"), rec(2, "Bob", "2026-03-05T08:00:00+02:00")),
                List.of(rec(3, "Cy", "2026-03-02T00:00:00Z"), rec(4, "Di", null))));
        Spec spec = new Spec();
        spec.incremental = updatedAt();

        JobTaskResult result = spec.run(source, new FakeDestination());

        assertThat(source.watermark.value()).isEqualTo("2000-01-01T00:00:00Z");
        assertThat(source.watermark.field()).isEqualTo("updated_at");
        assertThat(result.getWatermark()).isEqualTo("2026-03-05T08:00:00+02:00");
    }

    @Test
    void incremental_startsFromTheLastRun_unlessAnOverrideIsGiven() throws Exception {
        tracker.watermarks.put("fake_job", "2026-01-01T00:00:00Z");
        Spec spec = new Spec();
        spec.incremental = updatedAt();

        FakeSource source = new FakeSource(List.of(List.of()));
        JobTaskResult nothingNew = spec.run(source, new FakeDestination());
        assertThat(source.watermark.value()).isEqualTo("2026-01-01T00:00:00Z");
        assertThat(nothingNew.getWatermark()).isEqualTo("2026-01-01T00:00:00Z");

        spec.options = new RunOptions(false, "2025-06-01T00:00:00Z", null);
        FakeSource replay = new FakeSource(List.of(List.of()));
        spec.run(replay, new FakeDestination());
        assertThat(replay.watermark.value()).isEqualTo("2025-06-01T00:00:00Z");
    }

    @Test
    void holdOnFailure_keepsTheWatermark_whileAdvancePastFailuresFollowsTheLoadedRecords() throws Exception {
        List<List<Map<String, Object>>> pages = List.of(List.of(
                rec(1, "Ann", "2026-03-01T00:00:00Z"), rec(2, "Bad", "2026-03-09T00:00:00Z"), rec(3, "Cy", "2026-03-03T00:00:00Z")));
        FakeDestination destination = new FakeDestination();
        destination.refuse = row -> "Bad".equals(row.get("name")) ? "check constraint (SQLState 23514)" : null;
        Spec spec = new Spec();
        spec.incremental = updatedAt();

        assertThat(spec.run(new FakeSource(pages), destination).getWatermark()).isEqualTo("2000-01-01T00:00:00Z");

        spec.errorHandling = new ErrorHandling(null, null, "advance_past_failures");
        assertThat(spec.run(new FakeSource(pages), destination).getWatermark()).isEqualTo("2026-03-03T00:00:00Z");
    }

    // ------------------------------------------------------------------ dry runs, checkpoints, resume

    @Test
    void aDryRun_transformsButWritesNothing_andLeavesTheWatermark() throws Exception {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann", "2026-03-01T00:00:00Z"), rec(2, null, null))));
        FakeDestination destination = new FakeDestination();
        Spec spec = new Spec();
        spec.incremental = updatedAt();
        spec.transform = new TransformDefinition(null, List.of("name"), null, null);
        spec.options = new RunOptions(true, null, null);

        JobTaskResult result = spec.run(source, destination);

        assertThat(result.getRecordsLoaded()).isEqualTo(1);
        assertThat(result.getRecordsFailed()).isEqualTo(1);
        assertThat(result.getWatermark()).isNull();
        assertThat(destination.opened).isFalse();
        assertThat(tracker.log).isEmpty();
        assertThat(tracker.checkpoints).isEmpty();
    }

    @Test
    void aCheckpointIsSavedAfterEveryPage_andAResumedRunCarriesOnFromIt() throws Exception {
        List<List<Map<String, Object>>> pages = List.of(
                List.of(rec(1, "a", "2026-03-01T00:00:00Z")),
                List.of(rec(2, "b", "2026-03-02T00:00:00Z")),
                List.of(rec(3, "c", "2026-03-03T00:00:00Z")));
        FakeSource first = new FakeSource(pages);
        FakeDestination destination = new FakeDestination();
        Spec spec = new Spec();
        spec.incremental = updatedAt();
        spec.performance = performance(null, 2, null); // the first run stops after two pages

        assertThatThrownBy(() -> spec.run(first, destination)).hasMessageContaining("maxPages");
        assertThat(tracker.checkpoints).hasSize(2);
        String checkpoint = tracker.checkpoints.getLast();

        tracker.watermarks.put("fake_job", "2099-01-01T00:00:00Z"); // must not be used: the resumed run reads what the failed one would have
        FakeSource second = new FakeSource(pages);
        spec.performance = performance(null, null, null);
        spec.options = RunOptions.resume(new ResumePoint(41L, checkpoint));
        JobTaskResult result = spec.run(second, destination);

        assertThat(second.cursorsRead).containsExactly(2);
        assertThat(second.watermark.value()).isEqualTo("2000-01-01T00:00:00Z");
        assertThat(result.getRecordsRead()).isEqualTo(3);
        assertThat(result.getRecordsLoaded()).isEqualTo(3);
        assertThat(result.getPages()).isEqualTo(3);
        assertThat(result.getWatermark()).isEqualTo("2026-03-03T00:00:00Z");
        assertThat(destination.batches).extracting(batch -> batch.getFirst().get("id")).containsExactly(1, 2, 3);
    }

    @Test
    void resumingARunThatHadReadItsLastPage_isRefused() throws Exception {
        Spec spec = new Spec();
        spec.run(new FakeSource(List.of(List.of(rec(1, "a")))), new FakeDestination());
        spec.options = RunOptions.resume(new ResumePoint(41L, tracker.checkpoints.getLast()));

        assertThatThrownBy(() -> spec.run(new FakeSource(List.of(List.of(rec(1, "a")))), new FakeDestination()))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("nothing to resume");
    }

    @Test
    void aResumedRunWithoutACheckpoint_startsOver() throws Exception {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "a"))));
        Spec spec = new Spec();
        spec.options = RunOptions.resume(new ResumePoint(41L, null));

        assertThat(spec.run(source, new FakeDestination()).getRecordsLoaded()).isEqualTo(1);
        assertThat(source.cursorsRead).containsExactly((Object) null);
    }

    @Test
    void aResumedRun_savesItsStartingPointAtOnce() throws Exception {
        String saved = new Checkpoint(1, 1, 1, 1, 0, 0, "2000-01-01T00:00:00Z", null).toJson();
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "a")), List.of(rec(2, "b"))));
        source.failures.add(new NonRetryableException("down again"));
        Spec spec = new Spec();
        spec.options = RunOptions.resume(new ResumePoint(41L, saved));

        assertThatThrownBy(() -> spec.run(source, new FakeDestination())).hasMessage("down again");
        assertThat(tracker.checkpoints).containsExactly(saved);
    }

    @Test
    void checkpointCursors_surviveJson() {
        Checkpoint withInstant = new Checkpoint(java.time.Instant.parse("2026-01-02T03:04:05Z"), 1, 0, 0, 0, 0, null, null);
        assertThat(Checkpoint.fromJson(withInstant.toJson()).cursor()).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(Checkpoint.fromJson(new Checkpoint(12L, 1, 0, 0, 0, 0, null, null).toJson()).cursor()).isEqualTo(12);
        assertThat(Checkpoint.fromJson(new Checkpoint("/next?page=2", 1, 0, 0, 0, 0, null, null).toJson()).cursor())
                .isEqualTo("/next?page=2");
    }

    @Test
    void aWriteLogFailure_doesNotHideWhyThePageFailed() {
        PipelineServices broken = new PipelineServices(services.secrets(), services.rateLimiters(), sleeps::add,
                new InMemoryTracker() {
                    @Override
                    public void logWrites(List<WriteLogEntry> entries) {
                        throw new IllegalStateException("tracking database is down");
                    }
                });
        ConnectionDefinition in = new ConnectionDefinition("in", "fake", null, Map.of());
        ConnectionDefinition out = new ConnectionDefinition("out", "fake", null, Map.of());
        JobDefinition definition = new JobDefinition("fake_job", null, true, null, null,
                new EndpointDefinition("in", Map.of()), new EndpointDefinition("out", Map.of()),
                new TransformDefinition(null, List.of("name"), null, null), null,
                new ErrorHandling("fail_fast", null, null), null, performance(null, null, null), null, null, null);
        FakeSource source = new FakeSource(List.of(List.of(rec(1, null))));
        ResolvedJob job = new ResolvedJob(definition, "FAKE", "jobs/fake.yml",
                SourceBinding.bind(source, in, Map.of()), DestinationBinding.bind(new FakeDestination(), out, Map.of()));
        PipelineTask task = new PipelineTask(job, new RecordTransformer(definition.transform(), null),
                new GenericHandler(), broken, new RunContext(7L, "fake_job", RunOptions.NONE));

        assertThatThrownBy(task::execute)
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("fail_fast")
                .satisfies(ex -> assertThat(ex.getSuppressed()).singleElement()
                        .satisfies(suppressed -> assertThat(suppressed).hasMessage("tracking database is down")));
    }
}
