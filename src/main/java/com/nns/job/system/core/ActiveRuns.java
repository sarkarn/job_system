package com.nns.job.system.core;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The runs in progress in this application. A run is added in the transaction that creates it,
 * before it commits, and removed once its end is committed. So a RUNNING row that is not here
 * belongs to an application that stopped (this deployment runs on one node).
 */
@Component
public class ActiveRuns {

    private final Map<Long, RunControl> runs = new ConcurrentHashMap<>();

    void add(RunControl run) {
        runs.put(run.runId(), run);
    }

    void remove(Long runId) {
        runs.remove(runId);
    }

    public Optional<RunControl> get(Long runId) {
        return Optional.ofNullable(runs.get(runId));
    }

    public boolean contains(Long runId) {
        return runs.containsKey(runId);
    }

    public Collection<RunControl> all() {
        return runs.values();
    }

    public int size() {
        return runs.size();
    }
}
