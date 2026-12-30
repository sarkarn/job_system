package io.github.sarkarn.kheya.ops;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.ActiveRuns;
import io.github.sarkarn.kheya.core.RunControl;
import io.github.sarkarn.kheya.service.JobInstanceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Every {@code kheya.runs.heartbeat-interval}, stamps this node's runs as alive, so other
 * nodes do not take them for abandoned, and picks up cancel requests other nodes left for them.
 */
@Slf4j
@Component
public class RunHeartbeat {

    private final ActiveRuns activeRuns;
    private final JobInstanceService runs;
    private final TaskScheduler scheduler;
    private final KheyaProperties.RunSettings settings;

    public RunHeartbeat(ActiveRuns activeRuns, JobInstanceService runs, TaskScheduler scheduler,
                        KheyaProperties properties) {
        this.activeRuns = activeRuns;
        this.runs = runs;
        this.scheduler = scheduler;
        this.settings = properties.runs();
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        log.info("This node is '{}'", activeRuns.nodeId());
        scheduler.scheduleWithFixedDelay(this::beatSafely, settings.heartbeatInterval());
    }

    private void beatSafely() {
        try {
            beat();
        } catch (RuntimeException ex) {
            log.error("Run heartbeat failed", ex);
        }
    }

    /** One beat. @return how many runs it cancelled */
    public int beat() {
        List<Long> ids = activeRuns.all().stream().map(RunControl::runId).toList();
        if (ids.isEmpty()) {
            return 0;
        }
        runs.heartbeat(ids);
        int cancelled = 0;
        for (Map.Entry<Long, String> request : runs.cancelRequests(ids).entrySet()) {
            RunControl control = activeRuns.get(request.getKey()).orElse(null);
            if (control != null && control.cancel(request.getValue())) {
                log.warn("Run {} of job '{}' cancelled from another node: {}", control.runId(), control.jobName(),
                        request.getValue());
                cancelled++;
            }
        }
        return cancelled;
    }
}
