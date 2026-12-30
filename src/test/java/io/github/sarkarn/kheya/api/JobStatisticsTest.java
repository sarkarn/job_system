package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class JobStatisticsTest {

    private static JobInstance run(RunStatus status, long seconds, long read, long failed) {
        JobInstance run = new JobInstance();
        run.setStatus(status);
        Instant start = Instant.parse("2026-12-01T00:00:00Z");
        run.setStartTime(start);
        run.setEndTime(start.plusSeconds(seconds));
        run.setRecordsRead(read);
        run.setRecordsLoaded(read - failed);
        run.setRecordsFailed(failed);
        return run;
    }

    @Test
    void countsStatuses_andWorksOutRatesAveragesAndThe95thPercentile() {
        List<JobInstance> runs = new ArrayList<>();
        for (int i = 1; i <= 18; i++) {
            runs.add(run(RunStatus.SUCCEEDED, i, 100, 0));
        }
        runs.add(run(RunStatus.PARTIAL, 19, 100, 10));
        runs.add(run(RunStatus.FAILED, 200, 0, 0));
        Instant lastSuccess = Instant.parse("2026-12-28T02:00:00Z");

        JobController.JobStats stats = JobStatistics.of("customers", runs, lastSuccess);

        assertThat(stats.runs()).isEqualTo(20);
        assertThat(stats.byStatus()).containsEntry(RunStatus.SUCCEEDED, 18).containsEntry(RunStatus.PARTIAL, 1)
                .containsEntry(RunStatus.FAILED, 1);
        assertThat(stats.successRate()).isEqualTo(0.9);
        // 1..19 s and 200 s: mean 19.5 s; the 19th of 20 sorted durations is 19 s.
        assertThat(stats.averageDurationMs()).isEqualTo(19_500);
        assertThat(stats.p95DurationMs()).isEqualTo(19_000);
        assertThat(stats.averageRecordsRead()).isEqualTo(95.0);
        assertThat(stats.averageRecordsFailed()).isEqualTo(0.5);
        assertThat(stats.lastSucceededAt()).isEqualTo(lastSuccess);
    }

    @Test
    void withNoRuns_theFiguresAreEmpty() {
        JobController.JobStats stats = JobStatistics.of("customers", List.of(), null);

        assertThat(stats.runs()).isZero();
        assertThat(stats.successRate()).isNull();
        assertThat(stats.p95DurationMs()).isNull();
    }
}
