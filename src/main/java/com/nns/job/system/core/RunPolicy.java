package com.nns.job.system.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * How a job's runs are controlled, from the top-level fields of its definition file:
 *
 * <pre>
 * "timeoutMinutes": 90,               a run still going after this long is cancelled
 *                                     (default job-system.runs.max-duration)
 * "onOverlap": "queue",               a start while the job runs: "skip" (default, refused) or "queue"
 * "queueLimit": 1,                    how many starts may wait in "queue" mode (default 1)
 * "onSuccess": ["load_marts"],        jobs to start when a run ends SUCCEEDED,
 * "onPartial": [...],                 PARTIAL,
 * "onFailure": ["cleanup"]            or FAILED
 * </pre>
 *
 * @param timeout {@code null} to use {@code job-system.runs.max-duration}
 */
public record RunPolicy(Duration timeout, Overlap onOverlap, int queueLimit,
                        List<String> onSuccess, List<String> onPartial, List<String> onFailure) {

    /** What happens to a start while the job is running. */
    public enum Overlap {
        /** Refused: 409 for the API, skipped with a warning for the schedule. */
        SKIP,
        /** Recorded as a QUEUED run that starts when the job is free. */
        QUEUE
    }

    public static final RunPolicy DEFAULT = new RunPolicy(null, Overlap.SKIP, 1, List.of(), List.of(), List.of());

    public RunPolicy {
        onOverlap = onOverlap == null ? Overlap.SKIP : onOverlap;
        onSuccess = onSuccess == null ? List.of() : List.copyOf(onSuccess);
        onPartial = onPartial == null ? List.of() : List.copyOf(onPartial);
        onFailure = onFailure == null ? List.of() : List.copyOf(onFailure);
    }

    /**
     * The policy written in a job definition file.
     *
     * @throws IllegalArgumentException naming the field that is wrong
     */
    public static RunPolicy of(Integer timeoutMinutes, String onOverlap, Integer queueLimit,
                               List<String> onSuccess, List<String> onPartial, List<String> onFailure) {
        if (timeoutMinutes != null && timeoutMinutes < 1) {
            throw new IllegalArgumentException("timeoutMinutes must be at least 1, was " + timeoutMinutes);
        }
        Overlap overlap = overlap(onOverlap);
        if (queueLimit != null) {
            if (overlap != Overlap.QUEUE) {
                throw new IllegalArgumentException("queueLimit is only used with \"onOverlap\": \"queue\"");
            }
            if (queueLimit < 1) {
                throw new IllegalArgumentException("queueLimit must be at least 1, was " + queueLimit);
            }
        }
        return new RunPolicy(timeoutMinutes == null ? null : Duration.ofMinutes(timeoutMinutes), overlap,
                queueLimit == null ? 1 : queueLimit,
                names("onSuccess", onSuccess), names("onPartial", onPartial), names("onFailure", onFailure));
    }

    private static Overlap overlap(String value) {
        if (value == null) {
            return Overlap.SKIP;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "skip" -> Overlap.SKIP;
            case "queue" -> Overlap.QUEUE;
            default -> throw new IllegalArgumentException("onOverlap must be \"skip\" or \"queue\", was \"" + value + "\"");
        };
    }

    private static List<String> names(String field, List<String> names) {
        if (names == null) {
            return List.of();
        }
        List<String> checked = new ArrayList<>();
        for (String name : names) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException(field + " holds an empty job name");
            }
            if (checked.contains(name)) {
                throw new IllegalArgumentException(field + " names job '" + name + "' twice");
            }
            checked.add(name);
        }
        return checked;
    }

    /** How many starts may wait while the job runs: 0 unless the job queues. */
    public int queueCapacity() {
        return onOverlap == Overlap.QUEUE ? queueLimit : 0;
    }

    /** The jobs to start after a run that ended with this status. */
    public List<String> chainedOn(RunStatus status) {
        return switch (status) {
            case SUCCEEDED -> onSuccess;
            case PARTIAL -> onPartial;
            case FAILED -> onFailure;
            default -> List.of();
        };
    }

    /** Every job this job may start, whatever the status. */
    public Set<String> chainTargets() {
        Set<String> all = new LinkedHashSet<>(onSuccess);
        all.addAll(onPartial);
        all.addAll(onFailure);
        return all;
    }
}
