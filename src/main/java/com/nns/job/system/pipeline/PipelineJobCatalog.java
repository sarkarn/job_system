package com.nns.job.system.pipeline;

import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.connector.ConnectorRegistry;
import com.nns.job.system.core.JobCatalog;
import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.ratelimit.RateLimiterRegistry;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.definition.DefinitionException;
import com.nns.job.system.definition.DefinitionLoader;
import com.nns.job.system.definition.ResolvedJob;
import com.nns.job.system.secret.SecretResolver;
import org.springframework.core.env.Environment;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The pipeline jobs defined in YAML (job-system.definitions.location). Loaded once at startup;
 * any invalid definition stops the application with a message listing every problem.
 * Restart to pick up changes.
 */
@Component
public class PipelineJobCatalog implements JobCatalog {

    private static final GenericHandler DEFAULT_HANDLER = new GenericHandler();

    private final List<JobFactory> factories;

    public PipelineJobCatalog(ResourcePatternResolver resources,
                              Environment environment,
                              JobSystemProperties properties,
                              ConnectorRegistry connectors,
                              Map<String, RecordHook> hooks,
                              Map<String, GenericHandler> handlers,
                              SecretResolver secrets,
                              RateLimiterRegistry rateLimiters,
                              Sleeper sleeper,
                              PipelineTracker tracker) {
        List<ResolvedJob> jobs = new DefinitionLoader(resources, properties.definitions().location(),
                properties.environment(), environment, connectors).load();
        PipelineServices services = new PipelineServices(secrets, rateLimiters, sleeper, tracker);

        List<String> problems = new ArrayList<>();
        List<JobFactory> built = new ArrayList<>();
        for (ResolvedJob job : jobs) {
            String where = job.file() + " (job '" + job.jobCode() + "')";
            try {
                RecordHook hook = bean(hooks, job.definition().transform().hook(), "transform.hook", "RecordHook");
                GenericHandler handler = bean(handlers, job.definition().handler(), "handler", "GenericHandler");
                RecordTransformer transformer = new RecordTransformer(job.definition().transform(), hook);
                built.add(new PipelineJobFactory(job, transformer, handler != null ? handler : DEFAULT_HANDLER, services));
            } catch (IllegalArgumentException ex) {
                problems.add(where + ": " + ex.getMessage());
            }
        }
        if (!problems.isEmpty()) {
            throw new DefinitionException(problems);
        }
        this.factories = List.copyOf(built);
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
