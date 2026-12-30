package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.db.entity.JobInstance;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * Works out {@link JobController.JobStats} from a list of finished runs. Computed here rather than
 * in SQL, so the figures are the same on PostgreSQL and on H2.
 */
final class JobStatistics {

    private JobStatistics() {
    }

    static JobController.JobStats of(String jobName, List<JobInstance> runs, Instant lastSucceededAt) {
        Map<RunStatus, Integer> byStatus = new EnumMap<>(RunStatus.class);
        for (JobInstance run : runs) {
            byStatus.merge(run.getStatus(), 1, Integer::sum);
        }
        if (runs.isEmpty()) {
            return new JobController.JobStats(jobName, 0, byStatus, null, null, null, null, null, null, lastSucceededAt);
        }
        long[] durations = runs.stream()
                .filter(run -> run.getStartTime() != null && run.getEndTime() != null)
                .mapToLong(run -> Duration.between(run.getStartTime(), run.getEndTime()).toMillis())
                .sorted()
                .toArray();
        Long average = durations.length == 0 ? null : Math.round(java.util.Arrays.stream(durations).average().orElse(0));
        // Nearest rank: the smallest duration that at least 95% of the runs did not exceed.
        Long p95 = durations.length == 0 ? null : durations[(int) Math.ceil(0.95 * durations.length) - 1];
        double successRate = byStatus.getOrDefault(RunStatus.SUCCEEDED, 0) / (double) runs.size();
        return new JobController.JobStats(jobName, runs.size(), byStatus, round(successRate), average, p95,
                average(runs, JobInstance::getRecordsRead), average(runs, JobInstance::getRecordsLoaded),
                average(runs, JobInstance::getRecordsFailed), lastSucceededAt);
    }

    private static Double average(List<JobInstance> runs, ToLongFunction<JobInstance> field) {
        return round(runs.stream().mapToLong(field).average().orElse(0));
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }
}
