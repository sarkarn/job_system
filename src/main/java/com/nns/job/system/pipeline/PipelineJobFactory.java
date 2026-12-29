package com.nns.job.system.pipeline;

import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.NotificationSettings;
import com.nns.job.system.definition.DefinitionMasker;
import com.nns.job.system.core.RunContext;
import com.nns.job.system.core.RunOptions;
import com.nns.job.system.core.error.InvalidRunRequestException;
import com.nns.job.system.definition.Incremental;
import com.nns.job.system.core.Task;
import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.definition.ResolvedJob;

import java.util.List;
import java.util.Map;

/** Makes a pipeline job defined in JSON runnable like any other job: one PipelineTask per run. */
public final class PipelineJobFactory implements JobFactory {

    private final ResolvedJob job;
    private final RecordTransformer transformer;
    private final GenericHandler handler;
    private final PipelineServices services;

    public PipelineJobFactory(ResolvedJob job, RecordTransformer transformer, GenericHandler handler,
                       PipelineServices services) {
        this.job = job;
        this.transformer = transformer;
        this.handler = handler;
        this.services = services;
    }

    ResolvedJob job() {
        return job;
    }

    @Override
    public String jobName() {
        return job.jobName();
    }

    @Override
    public String jobType() {
        return job.jobType();
    }

    @Override
    public String description() {
        return job.definition().description();
    }

    @Override
    public boolean enabled() {
        return job.definition().enabled();
    }

    @Override
    public JobSchedule schedule() {
        return job.definition().schedule();
    }

    @Override
    public NotificationSettings notification() {
        return job.definition().notification();
    }

    @Override
    public com.nns.job.system.core.RunPolicy runPolicy() {
        return job.definition().runPolicy();
    }

    /** The job's definition with secret values masked; secret references are kept. */
    @Override
    public Map<String, Object> describe() {
        return DefinitionMasker.mask(job.definition());
    }

    /**
     * The task itself is not retried: reads and writes are retried one by one inside it, and
     * retrying the whole task would read every page again.
     */
    @Override
    public RetryPolicy retryPolicy() {
        return RetryPolicy.noRetry();
    }

    @Override
    public List<Task> createTasks() {
        return createTasks(new RunContext(null, jobName(), RunOptions.NONE));
    }

    @Override
    public List<Task> createTasks(RunContext run) {
        return List.of(new PipelineTask(job, transformer, handler, services, run));
    }

    /** Pipeline jobs support dry runs, resuming, and (if incremental) a watermark override. */
    @Override
    public void checkOptions(RunOptions options) {
        Incremental incremental = job.definition().incremental();
        if (options.watermark() != null) {
            if (incremental == null) {
                throw new InvalidRunRequestException("Job '" + jobName() + "' is not incremental; it takes no watermark");
            }
            try {
                incremental.watermarkType().parse(options.watermark(), "watermark");
            } catch (IllegalArgumentException ex) {
                throw new InvalidRunRequestException(ex.getMessage());
            }
        }
        if (options.resumeFrom() != null && (options.dryRun() || options.watermark() != null)) {
            throw new InvalidRunRequestException("A resumed run takes no other options");
        }
        if (options.replayOf() != null && (options.dryRun() || options.watermark() != null || options.resumeFrom() != null)) {
            throw new InvalidRunRequestException("A replay takes no other options");
        }
    }
}
