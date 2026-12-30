package io.github.sarkarn.kheya.ops;

import io.github.sarkarn.kheya.core.ChainTarget;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.RunOutputs;
import io.github.sarkarn.kheya.core.RunParameters;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.RunListener;
import io.github.sarkarn.kheya.core.RunOrigin;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Starts the jobs a run's job names in {@code onSuccess}, {@code onPartial} or {@code onFailure}
 * when the run ends with that status (trigger CHAIN). Dry runs, replays and cancelled runs start
 * nothing. A chained start that is refused (the job is disabled, running and not queueing, ...)
 * is reported as a launch failure.
 */
@Slf4j
@Component
public class ChainReactions implements RunListener {

    /** Lazily: the runner hands its listeners, this one among them, to every run. */
    private final ObjectProvider<JobRunner> runner;

    public ChainReactions(ObjectProvider<JobRunner> runner) {
        this.runner = runner;
    }

    @Override
    public void runFinished(JobFactory job, JobInstance run) {
        if (run.isDryRun() || run.getReplayOfId() != null) {
            return;
        }
        List<ChainTarget> targets = job.runPolicy().chainedOn(run.getStatus());
        if (targets.isEmpty()) {
            return;
        }
        Map<String, Object> runParameters = RunParameters.read(run.getParameters());
        for (ChainTarget target : targets) {
            log.info("Run {} of job '{}' ended {}: starting job '{}'", run.getId(), job.jobName(), run.getStatus(),
                    target.job());
            runner.getObject().startAutomatically(target.job(), RunTrigger.CHAIN, RunOrigin.chainedFrom(run.getId()),
                    target.parametersFor(runParameters, RunOutputs.read(run.getOutputs())), true);
        }
    }
}
