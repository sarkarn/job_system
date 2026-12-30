package io.github.sarkarn.kheya.metrics;

import io.github.sarkarn.kheya.core.ActiveRuns;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.RunListener;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Run metrics, at /actuator/metrics and for any registry Micrometer exports to:
 * <ul>
 *   <li>{@code kheya.runs} (counter; job, status, trigger)</li>
 *   <li>{@code kheya.run.duration} (timer; job, status)</li>
 *   <li>{@code kheya.records} (counter; job, outcome = read, loaded, failed)</li>
 *   <li>{@code kheya.retries} (counter; job): tasks, page reads and batch writes tried again</li>
 *   <li>{@code kheya.runs.active} (gauge): runs in progress</li>
 * </ul>
 * Dry runs are counted under {@code kheya.runs} only, with trigger plus "_DRY_RUN".
 */
@Component
public class JobMetrics implements RunListener {

    private final MeterRegistry registry;

    public JobMetrics(MeterRegistry registry, ActiveRuns activeRuns) {
        this.registry = registry;
        Gauge.builder("kheya.runs.active", activeRuns, ActiveRuns::size)
                .description("Runs in progress").register(registry);
    }

    @Override
    public void runFinished(JobFactory job, JobInstance run) {
        String code = job.jobName();
        String status = run.getStatus().name();
        String trigger = run.getTriggerSource() + (run.isDryRun() ? "_DRY_RUN" : "");
        Counter.builder("kheya.runs").description("Finished runs")
                .tags("job", code, "status", status, "trigger", trigger).register(registry).increment();
        if (run.isDryRun()) {
            return;
        }
        if (run.getStartTime() != null && run.getEndTime() != null) {
            Timer.builder("kheya.run.duration").description("How long runs took")
                    .tags("job", code, "status", status).register(registry)
                    .record(Duration.between(run.getStartTime(), run.getEndTime()));
        }
        records(code, "read", run.getRecordsRead());
        records(code, "loaded", run.getRecordsLoaded());
        records(code, "failed", run.getRecordsFailed());
    }

    @Override
    public void retrying(String jobName, Throwable error) {
        Counter.builder("kheya.retries").description("Tasks, page reads and batch writes tried again")
                .tags("job", jobName).register(registry).increment();
    }

    private void records(String code, String outcome, long count) {
        Counter.builder("kheya.records").description("Records by outcome")
                .tags("job", code, "outcome", outcome).register(registry).increment(count);
    }
}
