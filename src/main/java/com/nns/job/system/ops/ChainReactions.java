package com.nns.job.system.ops;

import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.RunListener;
import com.nns.job.system.core.RunOrigin;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.db.entity.JobInstance;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;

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
        List<String> targets = job.runPolicy().chainedOn(run.getStatus());
        for (String target : targets) {
            log.info("Run {} of job '{}' ended {}: starting job '{}'", run.getId(), job.jobName(), run.getStatus(), target);
            runner.getObject().startAutomatically(target, RunTrigger.CHAIN, RunOrigin.chainedFrom(run.getId()), true);
        }
    }
}
