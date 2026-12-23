package com.nns.job.system.pipeline;

import com.nns.job.system.connector.DestinationBinding;
import com.nns.job.system.connector.DestinationConnector;
import com.nns.job.system.connector.DestinationWriter;
import com.nns.job.system.connector.LoadResult;
import com.nns.job.system.connector.Page;
import com.nns.job.system.connector.SourceBinding;
import com.nns.job.system.connector.SourceConnector;
import com.nns.job.system.connector.SourceReader;
import com.nns.job.system.core.JobTaskResult;
import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.error.NonRetryableException;
import com.nns.job.system.core.error.RetryableException;
import com.nns.job.system.core.ratelimit.RateLimiterRegistry;
import com.nns.job.system.definition.ConnectionDefinition;
import com.nns.job.system.definition.EndpointDefinition;
import com.nns.job.system.definition.JobDefinition;
import com.nns.job.system.definition.Performance;
import com.nns.job.system.definition.ResolvedJob;
import com.nns.job.system.definition.TransformDefinition;
import com.nns.job.system.secret.SecretResolver;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PipelineTaskTest {

    /** A source serving fixed pages; the cursor is the index of the next page. */
    static final class FakeSource implements SourceConnector<Void> {
        final List<List<Map<String, Object>>> pages;
        final List<RuntimeException> failures = new ArrayList<>();
        final AtomicInteger reads = new AtomicInteger();
        Map<String, Object> openedWith;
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
        public SourceReader open(String connectionName, Map<String, Object> config, Void options) {
            openedWith = config;
            return new SourceReader() {
                @Override
                public Page read(Object cursor, int pageSize) {
                    reads.incrementAndGet();
                    if (!failures.isEmpty()) {
                        throw failures.removeFirst();
                    }
                    int index = cursor == null ? 0 : (Integer) cursor;
                    return new Page(pages.get(index), index + 1 < pages.size() ? index + 1 : null);
                }

                @Override
                public void close() {
                    closed = true;
                }
            };
        }
    }

    static final class FakeDestination implements DestinationConnector<Void> {
        final List<List<Map<String, Object>>> batches = new ArrayList<>();
        final List<RuntimeException> failures = new ArrayList<>();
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
            return new DestinationWriter() {
                @Override
                public LoadResult write(List<Map<String, Object>> rows) {
                    if (!failures.isEmpty()) {
                        throw failures.removeFirst();
                    }
                    batches.add(List.copyOf(rows));
                    return new LoadResult(rows.size());
                }

                @Override
                public void close() {
                    closed = true;
                }
            };
        }
    }

    private final List<Duration> sleeps = new ArrayList<>();
    private final MockEnvironment environment = new MockEnvironment();
    private final PipelineServices services = new PipelineServices(
            new SecretResolver(environment), new RateLimiterRegistry(), sleeps::add);

    private static Map<String, Object> rec(int id, String name) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", id);
        record.put("name", name);
        return record;
    }

    private PipelineTask task(FakeSource source, FakeDestination destination, Performance performance,
                              TransformDefinition transform, RecordHook hook, Map<String, Object> sourceConfig) {
        ConnectionDefinition in = new ConnectionDefinition("in", "fake", null, sourceConfig);
        ConnectionDefinition out = new ConnectionDefinition("out", "fake", null, Map.of());
        JobDefinition definition = new JobDefinition("fake_job", null, true, null, null,
                new EndpointDefinition("in", Map.of()), new EndpointDefinition("out", Map.of()),
                transform, performance, null);
        ResolvedJob job = new ResolvedJob(definition, "FAKE", "jobs/fake.yml",
                SourceBinding.bind(source, in, Map.of()), DestinationBinding.bind(destination, out, Map.of()));
        return new PipelineTask(job, new RecordTransformer(definition.transform(), hook), new GenericHandler(), services);
    }

    private static Performance performance(Integer loadBatchSize, Integer maxPages, Integer maxAttempts) {
        return new Performance(10, loadBatchSize, maxPages, maxAttempts, List.of(1.0, 2.0), 0.0, null, null);
    }

    @Test
    void readsEveryPage_transforms_andWritesInBatches() throws Exception {
        FakeSource source = new FakeSource(List.of(
                List.of(rec(1, " Ann "), rec(2, "Bob"), rec(3, "Cy")),
                List.of(rec(4, "Di"))));
        FakeDestination destination = new FakeDestination();
        TransformDefinition transform = new TransformDefinition(
                Map.of("customer_id", "id", "customer_name", Map.of("path", "name", "transform", "strip")),
                null, null, null);

        JobTaskResult result = task(source, destination, performance(2, null, null), transform, null, Map.of()).execute();

        assertThat(result.getRecordsRead()).isEqualTo(4);
        assertThat(result.getRecordsLoaded()).isEqualTo(4);
        assertThat(result.getPages()).isEqualTo(2);
        assertThat(result.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(destination.batches).extracting(List::size).containsExactly(2, 1, 1);
        assertThat(destination.batches.getFirst().getFirst()).containsEntry("customer_id", 1).containsEntry("customer_name", "Ann");
        assertThat(source.closed).isTrue();
        assertThat(destination.closed).isTrue();
    }

    @Test
    void rejectedRecords_areCounted_andTheRunEndsPartial_whileSkipsAreNot() throws Exception {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"), rec(2, null), rec(3, "skip-me"))));
        FakeDestination destination = new FakeDestination();
        TransformDefinition transform = new TransformDefinition(null, List.of("name"), null, null);
        RecordHook skipHook = (row, src) -> "skip-me".equals(row.get("name")) ? null : row;

        JobTaskResult result = task(source, destination, performance(null, null, null), transform, skipHook, Map.of()).execute();

        assertThat(result.getRecordsRead()).isEqualTo(3);
        assertThat(result.getRecordsLoaded()).isEqualTo(1);
        assertThat(result.getRecordsFailed()).isEqualTo(1);
        assertThat(result.status()).isEqualTo(RunStatus.PARTIAL);
    }

    @Test
    void retryableReadAndWriteErrors_areRetried_withTheConfiguredBackoff() throws Exception {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"))));
        source.failures.add(new RetryableException("HTTP 503"));
        FakeDestination destination = new FakeDestination();
        destination.failures.add(new RetryableException("deadlock", null, Duration.ofSeconds(5)));

        JobTaskResult result = task(source, destination, performance(null, null, 3),
                TransformDefinition.passThrough(), null, Map.of()).execute();

        assertThat(result.getRecordsLoaded()).isEqualTo(1);
        assertThat(source.reads).hasValue(2);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(5));
    }

    @Test
    void nonRetryableErrors_failAtOnce() {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"))));
        source.failures.add(new NonRetryableException("HTTP 404"));

        assertThatThrownBy(() -> task(source, new FakeDestination(), performance(null, null, 3),
                TransformDefinition.passThrough(), null, Map.of()).execute())
                .isInstanceOf(NonRetryableException.class).hasMessage("HTTP 404");
        assertThat(source.reads).hasValue(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void unclassifiedErrors_areNotRetried() {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"))));
        source.failures.add(new IllegalStateException("bug"));

        assertThatThrownBy(() -> task(source, new FakeDestination(), performance(null, null, 3),
                TransformDefinition.passThrough(), null, Map.of()).execute())
                .isInstanceOf(IllegalStateException.class);
        assertThat(source.reads).hasValue(1);
    }

    @Test
    void retriesStop_afterMaxAttempts() {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "Ann"))));
        for (int i = 0; i < 5; i++) {
            source.failures.add(new RetryableException("HTTP 503"));
        }

        assertThatThrownBy(() -> task(source, new FakeDestination(), performance(null, null, 2),
                TransformDefinition.passThrough(), null, Map.of()).execute())
                .isInstanceOf(RetryableException.class);
        assertThat(source.reads).hasValue(2);
    }

    @Test
    void stopsWithAnError_whenTheSourceHasMorePagesThanMaxPages() {
        FakeSource source = new FakeSource(List.of(List.of(rec(1, "a")), List.of(rec(2, "b")), List.of(rec(3, "c"))));
        FakeDestination destination = new FakeDestination();

        assertThatThrownBy(() -> task(source, destination, performance(null, 2, null),
                TransformDefinition.passThrough(), null, Map.of()).execute())
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("maxPages=2");
        assertThat(destination.batches).hasSize(2);
        assertThat(source.closed).isTrue();
    }

    @Test
    void secretsInTheConnectionConfig_areResolvedWhenTheRunOpensTheSource() throws Exception {
        environment.setProperty("secret.api_key", "s3cret");
        FakeSource source = new FakeSource(List.of(List.of()));

        task(source, new FakeDestination(), performance(null, null, null), TransformDefinition.passThrough(), null,
                Map.of("auth", Map.of("value", Map.of("secret", "api_key")))).execute();

        assertThat(source.openedWith).isEqualTo(Map.of("auth", Map.of("value", "s3cret")));
    }

    @Test
    void aMissingSecret_failsTheRunWithoutRetrying() {
        FakeSource source = new FakeSource(List.of(List.of()));

        assertThatThrownBy(() -> task(source, new FakeDestination(), performance(null, null, 3),
                TransformDefinition.passThrough(), null, Map.of("password", Map.of("secret", "nope"))).execute())
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("SECRET_NOPE");
        assertThat(sleeps).isEmpty();
    }
}
