package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.connector.jdbc.DataSourceRegistry;
import io.github.sarkarn.kheya.connector.jdbc.SqlTaskFactory;
import io.github.sarkarn.kheya.connector.rest.HttpCallTaskFactory;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.connector.ConnectorRegistry;
import io.github.sarkarn.kheya.core.JavaJobFactory;
import io.github.sarkarn.kheya.core.JobCatalog;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.TaskFactory;
import io.github.sarkarn.kheya.core.RunListener;
import io.github.sarkarn.kheya.core.breaker.CircuitBreakers;
import io.github.sarkarn.kheya.core.ratelimit.RateLimiterRegistry;
import io.github.sarkarn.kheya.core.retry.Sleeper;
import io.github.sarkarn.kheya.pipeline.GenericHandler;
import io.github.sarkarn.kheya.pipeline.PipelineJobFactory;
import io.github.sarkarn.kheya.pipeline.PipelineServices;
import io.github.sarkarn.kheya.pipeline.PipelineTracker;
import io.github.sarkarn.kheya.pipeline.RecordHook;
import io.github.sarkarn.kheya.pipeline.RecordTransformer;
import io.github.sarkarn.kheya.secret.SecretResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The jobs defined in JSON files (kheya.definitions.location): pipeline jobs, and Java jobs
 * whose tasks come from a {@link TaskFactory} bean. Loaded at startup; any invalid definition stops
 * the application with a message listing every problem. POST /api/v1/definitions/reload loads them again.
 */
@Component
public class JobDefinitionCatalog implements JobCatalog {

    private static final GenericHandler DEFAULT_HANDLER = new GenericHandler();

    private volatile List<JobFactory> factories;
    private final ResourcePatternResolver resources;
    private final Environment environment;
    private final KheyaProperties properties;
    private final ConnectorRegistry connectors;
    private final Map<String, RecordHook> hooks;
    private final Map<String, GenericHandler> handlers;
    private final Map<String, TaskFactory> taskFactories;
    private final PipelineServices services;
    private final DataSourceRegistry dataSources;

    public JobDefinitionCatalog(ResourcePatternResolver resources,
                              Environment environment,
                              KheyaProperties properties,
                              ConnectorRegistry connectors,
                              Map<String, RecordHook> hooks,
                              Map<String, GenericHandler> handlers,
                              Map<String, TaskFactory> taskFactories,
                              SecretResolver secrets,
                              RateLimiterRegistry rateLimiters,
                              Sleeper sleeper,
                              PipelineTracker tracker,
                              ObjectProvider<RunListener> listeners,
                              CircuitBreakers breakers,
                              DataSourceRegistry dataSources) {
        this.dataSources = dataSources;
        this.resources = resources;
        this.environment = environment;
        this.properties = properties;
        this.connectors = connectors;
        this.hooks = hooks;
        this.handlers = handlers;
        this.taskFactories = taskFactories;
        List<RunListener> runListeners = listeners.orderedStream().toList();
        this.services = new PipelineServices(secrets, rateLimiters, sleeper, tracker,
                (jobName, error) -> runListeners.forEach(listener -> {
                    try {
                        listener.retrying(jobName, error);
                    } catch (RuntimeException ignored) {
                        // a listener never changes the run
                    }
                }), breakers);

        this.factories = List.copyOf(load());
    }

    /**
     * Reads and checks the definitions again. Connection pools are not touched: they are opened by
     * runs, and a changed connection gets a new pool on its next run.
     *
     * @throws DefinitionException listing every problem; the jobs in use are unchanged
     */
    @Override
    public synchronized Collection<JobFactory> load() {
        List<String> problems = new ArrayList<>();
        List<JobFactory> built;
        try {
            built = build(problems);
        } catch (DefinitionException ex) {
            problems.addAll(0, ex.problems());
            built = List.of();
        }
        if (!problems.isEmpty()) {
            throw new DefinitionException(problems);
        }
        return List.copyOf(built);
    }

    @Override
    public void replace(Collection<JobFactory> jobs) {
        this.factories = List.copyOf(jobs);
    }

    /**
     * Reads the definitions again, as a restart would, and returns the problems that would stop
     * {@code jobName} from loading: its own, and those of shared files (connections, job types,
     * environments). The running jobs are not changed.
     */
    public List<String> validate(String jobName) {
        List<String> problems = new ArrayList<>();
        try {
            build(problems);
        } catch (DefinitionException ex) {
            problems.addAll(ex.problems());
        }
        String marker = "(job '" + jobName + "')";
        return problems.stream()
                .filter(problem -> problem.contains(marker) || !problem.contains("(job '"))
                .toList();
    }

    private List<JobFactory> build(List<String> problems) {
        DefinitionLoader.Loaded loaded = new DefinitionLoader(resources, properties.definitions().location(),
                properties.environment(), environment, connectors, taskFactories.keySet()).load();
        List<JobFactory> built = new ArrayList<>();
        for (DefinitionLoader.JavaJob job : loaded.javaJobs()) {
            String where = job.file() + " (job '" + job.definition().jobName() + "')";
            try {
                TaskFactory tasks = tasks(job);
                built.add(new JavaJobFactory(job.definition(), tasks, group(loaded, job.definition().group())));
            } catch (IllegalArgumentException ex) {
                problems.add(where + ": " + ex.getMessage());
            }
        }
        for (ResolvedJob job : loaded.pipelineJobs()) {
            String where = job.file() + " (job '" + job.jobName() + "')";
            try {
                RecordHook hook = bean(hooks, job.definition().transform().hook(), "transform.hook", "RecordHook");
                GenericHandler handler = bean(handlers, job.definition().handler(), "handler", "GenericHandler");
                RecordTransformer transformer = new RecordTransformer(job.definition().transform(), hook);
                built.add(new PipelineJobFactory(job, transformer, handler != null ? handler : DEFAULT_HANDLER, services,
                        group(loaded, job.definition().group())));
            } catch (IllegalArgumentException ex) {
                problems.add(where + ": " + ex.getMessage());
            }
        }
        return built;
    }

    /** The tasks of a job that is not a pipeline: its TaskFactory bean, or the call or statement it makes. */
    private TaskFactory tasks(DefinitionLoader.JavaJob job) {
        JavaJobDefinition definition = job.definition();
        if (definition.call() != null) {
            return new HttpCallTaskFactory(definition.jobName(), job.connection(), definition.call(),
                    definition.performance(), services.secrets(), services.rateLimiters(), services.breakers());
        }
        if (definition.sql() != null) {
            return new SqlTaskFactory(definition.jobName(), job.connection(), definition.sql(), definition.performance(),
                    services.secrets(), dataSources, services.rateLimiters(), services.breakers());
        }
        return bean(taskFactories, definition.factory(), "factory", "TaskFactory");
    }

    private static io.github.sarkarn.kheya.core.JobGroup group(DefinitionLoader.Loaded loaded, String name) {
        return name == null ? null : loaded.groups().get(name);
    }

    @Override
    public Collection<JobFactory> jobFactories() {
        return factories;
    }

    private static <T> T bean(Map<String, T> beans, String name, String field, String kind) {
        if (name == null || name.isBlank()) {
            return null;
        }
        T bean = beans.get(name);
        if (bean == null) {
            throw new IllegalArgumentException(field + ": no " + kind + " bean named '" + name + "' (available: "
                    + new TreeSet<>(beans.keySet()) + ")");
        }
        return bean;
    }
}
