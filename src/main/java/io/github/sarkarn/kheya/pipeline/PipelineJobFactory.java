package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.JobSchedule;
import io.github.sarkarn.kheya.connector.DestinationBinding;
import io.github.sarkarn.kheya.connector.SourceBinding;
import io.github.sarkarn.kheya.core.JobGroup;
import io.github.sarkarn.kheya.definition.ParamTemplates;
import io.github.sarkarn.kheya.core.JobParameters;
import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.definition.DefinitionMasker;
import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import io.github.sarkarn.kheya.definition.Incremental;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.definition.ResolvedJob;

import java.util.List;
import java.util.Map;

/** Makes a pipeline job defined in JSON runnable like any other job: one PipelineTask per run. */
public final class PipelineJobFactory implements JobFactory {

    private final ResolvedJob job;
    private final RecordTransformer transformer;
    private final GenericHandler handler;
    private final PipelineServices services;
    private final JobGroup group;
    private final JobParameters parameters;

    public PipelineJobFactory(ResolvedJob job, RecordTransformer transformer, GenericHandler handler,
                       PipelineServices services) {
        this(job, transformer, handler, services, null);
    }

    /** @param group the group the definition names; null for none */
    public PipelineJobFactory(ResolvedJob job, RecordTransformer transformer, GenericHandler handler,
                              PipelineServices services, JobGroup group) {
        this.job = job;
        this.transformer = transformer;
        this.handler = handler;
        this.services = services;
        this.group = group;
        this.parameters = job.definition().jobParameters();
    }

    @Override
    public JobGroup group() {
        return group;
    }

    @Override
    public JobParameters parameters() {
        return parameters;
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
        return job.definition().enabled() && (group == null || group.enabled());
    }

    @Override
    public JobSchedule schedule() {
        return job.definition().schedule();
    }

    @Override
    public NotificationSettings notification() {
        NotificationSettings own = job.definition().notification();
        return own != null || group == null ? own : group.notification();
    }

    @Override
    public io.github.sarkarn.kheya.core.RunPolicy runPolicy() {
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
        return List.of(new PipelineTask(withParameters(run.parameters()), transformer, handler, services, run));
    }

    /** The job with {@code {{param.x}}} in its source and destination options replaced by the run's values. */
    private ResolvedJob withParameters(Map<String, Object> parameters) {
        Map<String, Object> sourceOptions = job.definition().source().options();
        Map<String, Object> destinationOptions = job.definition().destination().options();
        boolean source = ParamTemplates.used(sourceOptions);
        boolean destination = ParamTemplates.used(destinationOptions);
        if (!source && !destination) {
            return job;
        }
        return new ResolvedJob(job.definition(), job.jobType(), job.file(),
                source ? rebind(job.source(), ParamTemplates.apply(job.source().connection().type(), sourceOptions, parameters)) : job.source(),
                destination ? rebind(job.destination(),
                        ParamTemplates.apply(job.destination().connection().type(), destinationOptions, parameters))
                        : job.destination());
    }

    private static <O> SourceBinding<O> rebind(SourceBinding<O> binding, Map<String, Object> options) {
        return SourceBinding.bind(binding.connector(), binding.connection(), options);
    }

    private static <O> DestinationBinding<O> rebind(DestinationBinding<O> binding, Map<String, Object> options) {
        return DestinationBinding.bind(binding.connector(), binding.connection(), options);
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
