package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.connector.ConnectorRegistry;
import io.github.sarkarn.kheya.connector.DestinationBinding;
import io.github.sarkarn.kheya.connector.DestinationConnector;
import io.github.sarkarn.kheya.connector.SourceBinding;
import io.github.sarkarn.kheya.connector.SourceConnector;
import io.github.sarkarn.kheya.core.ChainTarget;
import io.github.sarkarn.kheya.core.JobGroup;
import io.github.sarkarn.kheya.core.JobParameters;
import io.github.sarkarn.kheya.core.RunPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.PropertyResolver;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

/**
 * Loads job definitions from JSON files in a folder (classpath or file system):
 *
 * <pre>
 *   connections.json            name → {type, description, config, circuitBreaker}
 *   templates.json              name → a partial job (optional)
 *   job_types.json              TYPE → {source, destination, defaultTemplate, description} (optional)
 *   groups.json                 name → {description, enabled, maxConcurrent, notification} (optional)
 *   jobs/*.json                 one job per file, or {"jobs": [...]}
 *   environments/&lt;env&gt;.json    {"connections": {name: overrides}, "groups": {name: overrides},
 *                               "jobs": {jobName: overrides}} (optional)
 * </pre>
 *
 * A job with a {@code factory} is written in Java: the factory names the TaskFactory bean that
 * makes its tasks, and the file gives its name, description, enabled flag, schedule and
 * notifications. A job with {@code call} makes one HTTP request, and one with {@code sql} runs one
 * SQL statement. Any other job is a pipeline job, built by deep-merging, later wins: its
 * templates → its job file → the environment's overrides for it. Its templates are its own
 * {@code templates} list if it has one, otherwise its job type's {@code defaultTemplate}. Its job
 * type is {@code jobType} if set, otherwise the type in job_types.json matching (source connection
 * type, destination connection type). {@code ${...}} placeholders in any string are resolved from
 * the Spring environment.
 *
 * Every problem in every file is collected and reported together in one DefinitionException.
 */
@Slf4j
public class DefinitionLoader {

    private final ResourcePatternResolver resources;
    private final String location;
    private final String environment;
    private final PropertyResolver placeholders;
    private final ConnectorRegistry connectors;
    private final Set<String> taskFactories;

    /** A loader that does not check the {@code factory} of Java jobs against the beans that exist. */
    public DefinitionLoader(ResourcePatternResolver resources, String location, String environment,
                            PropertyResolver placeholders, ConnectorRegistry connectors) {
        this(resources, location, environment, placeholders, connectors, null);
    }

    /** @param taskFactories the names of the TaskFactory beans a Java job may name */
    public DefinitionLoader(ResourcePatternResolver resources, String location, String environment,
                            PropertyResolver placeholders, ConnectorRegistry connectors, Set<String> taskFactories) {
        this.taskFactories = taskFactories == null ? null : new TreeSet<>(taskFactories);
        this.resources = resources;
        this.location = location.endsWith("/") ? location : location + "/";
        this.environment = environment;
        this.placeholders = placeholders;
        this.connectors = connectors;
    }

    /**
     * A job that is not a pipeline (Java, HTTP call or SQL), and the file it is defined in.
     *
     * @param connection the connection a call or SQL job uses; null for a Java job
     */
    public record JavaJob(JavaJobDefinition definition, String file, ConnectionDefinition connection) {

        public JavaJob(JavaJobDefinition definition, String file) {
            this(definition, file, null);
        }
    }

    /** Every job defined: pipeline jobs and Java jobs, and the groups they may belong to. */
    public record Loaded(List<ResolvedJob> pipelineJobs, List<JavaJob> javaJobs, Map<String, JobGroup> groups) {

        public Loaded(List<ResolvedJob> pipelineJobs, List<JavaJob> javaJobs) {
            this(pipelineJobs, javaJobs, Map.of());
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    public Loaded load() {
        Problems problems = new Problems();
        String envFileName = "environments/" + environment + ".json";

        Map<String, Object> envFile = readMap(envFileName, problems);
        Set<String> unknownEnvKeys = new TreeSet<>(envFile.keySet());
        unknownEnvKeys.removeAll(Set.of("connections", "groups", "jobs"));
        if (!unknownEnvKeys.isEmpty()) {
            problems.add(envFileName, "unknown top-level keys " + unknownEnvKeys + " (allowed: connections, groups, jobs)");
        }
        Map<String, JobGroup> groups = loadGroups(section(envFile, "groups"), problems);

        Map<String, ConnectionDefinition> connections = loadConnections(section(envFile, "connections"), problems);
        Map<String, Object> templates = readMap("templates.json", problems);
        Map<String, JobTypeDefinition> jobTypes = loadJobTypes(problems);
        Map<String, Object> envJobs = section(envFile, "jobs");

        List<ResolvedJob> jobs = new ArrayList<>();
        List<JavaJob> javaJobs = new ArrayList<>();
        Map<String, String> fileOfName = new HashMap<>();
        for (Resource resource : jobFiles(problems)) {
            String file = "jobs/" + resource.getFilename();
            for (Map<String, Object> raw : jobsIn(read(resource, file, problems), file, problems)) {
                String name = raw.get("jobName") instanceof String s ? s : null;
                String where = name == null ? file : file + " (job '" + name + "')";
                if (name != null && fileOfName.putIfAbsent(name, file) != null) {
                    problems.add(where, "jobName is also used by " + fileOfName.get(name));
                    continue;
                }
                try {
                    Map<String, Object> envOverride = asMap(envJobs.get(name));
                    String group;
                    if (raw.containsKey("factory") || raw.containsKey("call") || raw.containsKey("sql")) {
                        JavaJob job = javaJob(raw, file, envOverride, connections);
                        group = job.definition().group();
                        javaJobs.add(job);
                    } else {
                        ResolvedJob job = resolve(raw, file, envOverride, templates, jobTypes, connections);
                        group = job.definition().group();
                        jobs.add(job);
                    }
                    if (group != null && !groups.containsKey(group)) {
                        problems.add(where, "group: unknown group '" + group + "' (" + defines("groups.json", groups.keySet()) + ")");
                    }
                } catch (IllegalArgumentException ex) {
                    problems.add(where, ex.getMessage());
                }
            }
        }
        for (String name : envJobs.keySet()) {
            if (!fileOfName.containsKey(name)) {
                problems.add(envFileName, "overrides unknown job '" + name + "'");
            }
        }

        checkChains(jobs, javaJobs, fileOfName.keySet(), problems);

        problems.throwIfAny();
        log.info("Loaded {} pipeline and {} Java job definition(s) from {} for environment '{}'", jobs.size(),
                javaJobs.size(), location, environment);
        return new Loaded(jobs, javaJobs, groups);
    }

    /** groups.json, with the environment's overrides. */
    private Map<String, JobGroup> loadGroups(Map<String, Object> envOverrides, Problems problems) {
        Map<String, Object> raw = readMap("groups.json", problems);
        for (String name : envOverrides.keySet()) {
            if (!raw.containsKey(name)) {
                problems.add("environments/" + environment + ".json", "overrides unknown group '" + name + "'");
            }
        }
        Map<String, JobGroup> groups = new TreeMap<>();
        raw.forEach((name, value) -> {
            try {
                if (!(value instanceof Map)) {
                    throw new IllegalArgumentException("must be a JSON object");
                }
                Map<String, Object> merged = resolvePlaceholders(DeepMerge.merge(asMap(value), asMap(envOverrides.get(name))), "");
                groups.put(name, ConfigMapper.convert(merged, GroupDefinition.class).toGroup(name));
            } catch (IllegalArgumentException ex) {
                problems.add("groups.json (group '" + name + "')", ex.getMessage());
            }
        });
        return groups;
    }

    /** The jobs of one file: the file itself, or each entry of its {@code jobs} list. */
    private static List<Map<String, Object>> jobsIn(Map<String, Object> file, String name, Problems problems) {
        if (file.isEmpty()) {
            return List.of();
        }
        if (!file.containsKey("jobs")) {
            return List.of(file);
        }
        if (file.size() != 1 || !(file.get("jobs") instanceof List<?> list)) {
            problems.add(name, "a file of several jobs holds only {\"jobs\": [...]}");
            return List.of();
        }
        List<Map<String, Object>> jobs = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) instanceof Map<?, ?> job) {
                jobs.add(asMap(job));
            } else {
                problems.add(name, "jobs[" + i + "] is not a JSON object");
            }
        }
        return jobs;
    }

    /** Paging settings, which a call or SQL job has no use for. */
    private static final Set<String> PAGING = Set.of("pageSize", "loadBatchSize", "maxPages");

    private JavaJob javaJob(Map<String, Object> jobFile, String file, Map<String, Object> envOverride,
                            Map<String, ConnectionDefinition> connections) {
        Map<String, Object> merged = resolvePlaceholders(DeepMerge.merge(jobFile, envOverride), "");
        Set<String> paging = new TreeSet<>(asMap(merged.get("performance")).keySet());
        paging.retainAll(PAGING);
        if (!paging.isEmpty()) {
            throw new IllegalArgumentException("performance: " + paging + " apply only to pipeline jobs");
        }
        JavaJobDefinition definition = ConfigMapper.convert(merged, JavaJobDefinition.class);
        Set<String> declared = definition.jobParameters().declared().keySet();
        ConnectionDefinition connection = null;
        if (definition.call() != null) {
            connection = connectionOfType("call", definition.call().connection(), "rest_api", connections);
            ParamTemplates.check("call", "rest_api", definition.call().templated(), declared);
        } else if (definition.sql() != null) {
            connection = connectionOfType("sql", definition.sql().connection(), "postgres", connections);
            Set<String> undeclared = new TreeSet<>(definition.sql().parsed().distinctNames());
            undeclared.removeAll(declared);
            if (!undeclared.isEmpty()) {
                throw new IllegalArgumentException("sql.statement: :name names undeclared parameter(s) " + undeclared
                        + " (declare them in \"parameters\")");
            }
        } else if (taskFactories != null && !taskFactories.contains(definition.factory())) {
            throw new IllegalArgumentException("factory: no TaskFactory bean named '" + definition.factory()
                    + "' (available: " + taskFactories + ")");
        }
        return new JavaJob(definition, file, connection);
    }

    private static ConnectionDefinition connectionOfType(String field, String name, String type,
                                                         Map<String, ConnectionDefinition> connections) {
        ConnectionDefinition connection = connections.get(name);
        if (connection == null) {
            throw new IllegalArgumentException(field + ".connection: unknown connection '" + name + "' ("
                    + defines("connections.json", connections.keySet()) + ")");
        }
        if (!type.equals(connection.type())) {
            throw new IllegalArgumentException(field + ".connection: connection '" + name + "' is of type '"
                    + connection.type() + "'; a " + field + " job needs a " + type + " connection");
        }
        return connection;
    }

    // ------------------------------------------------------------------ chains between jobs

    /**
     * Every job named in onSuccess, onPartial or onFailure must exist, and the chains, all three
     * lists taken together, must not loop: a job may not start itself, directly or through others.
     */
    private static void checkChains(List<ResolvedJob> jobs, List<JavaJob> javaJobs, Set<String> names,
                                    Problems problems) {
        Map<String, RunPolicy> policies = new TreeMap<>();
        Map<String, JobParameters> parameters = new HashMap<>();
        Map<String, String> files = new HashMap<>();
        for (ResolvedJob job : jobs) {
            policies.put(job.jobName(), job.definition().runPolicy());
            parameters.put(job.jobName(), job.definition().jobParameters());
            files.put(job.jobName(), job.file());
        }
        for (JavaJob job : javaJobs) {
            policies.put(job.definition().jobName(), job.definition().runPolicy());
            parameters.put(job.definition().jobName(), job.definition().jobParameters());
            files.put(job.definition().jobName(), job.file());
        }
        policies.forEach((name, policy) -> {
            String where = files.get(name) + " (job '" + name + "')";
            JobParameters own = parameters.get(name);
            checkTargets(where, "onSuccess", policy.onSuccess(), names, own, parameters, problems);
            checkTargets(where, "onPartial", policy.onPartial(), names, own, parameters, problems);
            checkTargets(where, "onFailure", policy.onFailure(), names, own, parameters, problems);
        });

        Set<List<String>> cycles = new LinkedHashSet<>();
        Set<String> visited = new HashSet<>();
        for (String name : policies.keySet()) {
            findCycles(name, policies, new ArrayList<>(), visited, cycles);
        }
        for (List<String> cycle : cycles) {
            String first = cycle.getFirst();
            problems.add(files.get(first) + " (job '" + first + "')", "chains form a loop: "
                    + String.join(" -> ", cycle) + " -> " + first
                    + " (a job may not start itself, directly or through other jobs)");
        }
    }

    /**
     * Each target exists, is given every parameter it requires and none it does not declare, and
     * takes {@code {{param.x}}} only from parameters this job declares.
     */
    private static void checkTargets(String where, String field, List<ChainTarget> targets, Set<String> names,
                                     JobParameters own, Map<String, JobParameters> parameters, Problems problems) {
        for (ChainTarget target : targets) {
            if (!names.contains(target.job())) {
                problems.add(where, field + ": unknown job '" + target.job() + "'");
                continue;
            }
            JobParameters declared = parameters.getOrDefault(target.job(), JobParameters.NONE);
            Set<String> missing = new TreeSet<>(declared.required());
            missing.removeAll(target.parameters().keySet());
            if (!missing.isEmpty()) {
                problems.add(where, field + ": job '" + target.job() + "' requires parameter(s) " + missing);
            }
            Set<String> unknown = new TreeSet<>(target.parameters().keySet());
            unknown.removeAll(declared.declared().keySet());
            if (!unknown.isEmpty()) {
                problems.add(where, field + ": job '" + target.job() + "' takes no parameter(s) " + unknown);
            }
            Set<String> undeclared = new TreeSet<>(target.referencedParameters());
            undeclared.removeAll(own.declared().keySet());
            if (!undeclared.isEmpty()) {
                problems.add(where, field + ": job '" + target.job() + "' is passed {{param.x}} of parameter(s) "
                        + undeclared + " that this job does not declare");
            }
        }
    }

    private static void findCycles(String name, Map<String, RunPolicy> policies, List<String> path,
                                   Set<String> visited, Set<List<String>> cycles) {
        int at = path.indexOf(name);
        if (at >= 0) {
            List<String> cycle = new ArrayList<>(path.subList(at, path.size()));
            // The same loop is found from each of its jobs: start it at its smallest name to report it once.
            int smallest = cycle.indexOf(cycle.stream().min(String::compareTo).orElseThrow());
            java.util.Collections.rotate(cycle, -smallest);
            cycles.add(List.copyOf(cycle));
            return;
        }
        RunPolicy policy = policies.get(name);
        if (policy == null || !visited.add(name)) {
            return;
        }
        path.add(name);
        for (String target : policy.chainTargets()) {
            findCycles(target, policies, path, visited, cycles);
        }
        path.removeLast();
    }

    // ------------------------------------------------------------------ one job

    private ResolvedJob resolve(Map<String, Object> jobFile, String file, Map<String, Object> envOverride,
                                Map<String, Object> templates, Map<String, JobTypeDefinition> jobTypes,
                                Map<String, ConnectionDefinition> connections) {
        Map<String, Object> withoutTemplates = DeepMerge.merge(jobFile, envOverride);
        ConnectionDefinition source = connection(withoutTemplates, "source", connections);
        ConnectionDefinition destination = connection(withoutTemplates, "destination", connections);
        String jobType = jobType(withoutTemplates, source, destination, jobTypes);

        Map<String, Object> merged = new LinkedHashMap<>();
        for (String template : templateNames(withoutTemplates, jobTypes.get(jobType))) {
            if (!(templates.get(template) instanceof Map)) {
                throw new IllegalArgumentException("templates: unknown template '" + template + "' ("
                        + defines("templates.json", templates.keySet()) + ")");
            }
            merged = DeepMerge.merge(merged, asMap(templates.get(template)));
        }
        merged = DeepMerge.merge(DeepMerge.merge(merged, jobFile), envOverride);
        merged = resolvePlaceholders(merged, "");

        JobDefinition definition = ConfigMapper.convert(merged, JobDefinition.class);
        // Connections may have changed through a template; look them up again from the final definition.
        source = connections.get(definition.source().connectionRef());
        destination = connections.get(definition.destination().connectionRef());
        if (source == null || destination == null) {
            String missing = source == null ? definition.source().connectionRef() : definition.destination().connectionRef();
            throw new IllegalArgumentException("unknown connection '" + missing + "' ("
                    + defines("connections.json", connections.keySet()) + ")");
        }
        if (jobType == null) {
            jobType = jobType(Map.of(), source, destination, jobTypes);
        }

        Set<String> declared = definition.jobParameters().declared().keySet();
        ParamTemplates.check("source", source.type(), definition.source().options(), declared);
        ParamTemplates.check("destination", destination.type(), definition.destination().options(), declared);
        SourceBinding<?> sourceBinding;
        DestinationBinding<?> destinationBinding;
        try {
            sourceBinding = SourceBinding.bind(connectors.source(source.type()), source, definition.source().options());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("source: " + ex.getMessage(), ex);
        }
        try {
            destinationBinding = bindDestination(connectors.destination(destination.type()), destination,
                    definition.destination().options());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("destination: " + ex.getMessage(), ex);
        }
        Incremental incremental = definition.incremental();
        if (incremental != null) {
            try {
                sourceBinding.checkIncremental(incremental.field());
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("incremental.field: " + ex.getMessage(), ex);
            }
        } else if (mentionsWatermark(definition.source().options())) {
            throw new IllegalArgumentException("source: {{watermark}} is used but the job has no incremental section");
        }
        return new ResolvedJob(definition, jobType, file, sourceBinding, destinationBinding);
    }

    private static boolean mentionsWatermark(Object node) {
        return switch (node) {
            case String text -> text.contains("{{watermark}}");
            case Map<?, ?> map -> map.values().stream().anyMatch(DefinitionLoader::mentionsWatermark);
            case List<?> list -> list.stream().anyMatch(DefinitionLoader::mentionsWatermark);
            case null, default -> false;
        };
    }

    private static <O> DestinationBinding<O> bindDestination(DestinationConnector<O> connector,
                                                             ConnectionDefinition connection,
                                                             Map<String, Object> options) {
        return DestinationBinding.bind(connector, connection, options);
    }

    private static ConnectionDefinition connection(Map<String, Object> job, String side,
                                                   Map<String, ConnectionDefinition> connections) {
        Object ref = asMap(job.get(side)).get("connectionRef");
        if (ref == null) {
            return null; // may come from a template; checked again after merging
        }
        ConnectionDefinition connection = connections.get(String.valueOf(ref));
        if (connection == null) {
            throw new IllegalArgumentException(side + ".connectionRef: unknown connection '" + ref
                    + "' (" + defines("connections.json", connections.keySet()) + ")");
        }
        return connection;
    }

    /** Where a name should have been defined, and the names that are, for an "unknown ..." problem. */
    private static String defines(String file, Collection<String> names) {
        return names.isEmpty() ? "there is no " + file + ", or it defines none"
                : file + " defines " + new TreeSet<>(names);
    }

    private static String jobType(Map<String, Object> job, ConnectionDefinition source, ConnectionDefinition destination,
                                  Map<String, JobTypeDefinition> jobTypes) {
        if (job.get("jobType") instanceof String declared) {
            if (!jobTypes.isEmpty() && !jobTypes.containsKey(declared)) {
                throw new IllegalArgumentException("jobType: unknown job type '" + declared + "' ("
                        + defines("job_types.json", jobTypes.keySet()) + ")");
            }
            return declared;
        }
        if (source == null || destination == null) {
            return null;
        }
        return jobTypes.entrySet().stream()
                .filter(e -> e.getValue().source().equals(source.type())
                        && e.getValue().destination().equals(destination.type()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse((source.type() + "_TO_" + destination.type()).toUpperCase(Locale.ROOT));
    }

    private static List<String> templateNames(Map<String, Object> job, JobTypeDefinition jobType) {
        Object own = job.get("templates");
        if (own instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        if (own != null) {
            throw new IllegalArgumentException("templates must be a list");
        }
        return jobType != null && jobType.defaultTemplate() != null ? List.of(jobType.defaultTemplate()) : List.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resolvePlaceholders(Map<String, Object> map, String path) {
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(key, resolveValue(value, path.isEmpty() ? key : path + "." + key)));
        return result;
    }

    @SuppressWarnings("unchecked")
    private Object resolveValue(Object value, String path) {
        if (value instanceof String text && text.contains("${")) {
            try {
                return placeholders.resolveRequiredPlaceholders(text);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(path + ": " + ex.getMessage(), ex);
            }
        }
        if (value instanceof Map<?, ?> nested) {
            return resolvePlaceholders((Map<String, Object>) nested, path);
        }
        if (value instanceof List<?> list) {
            List<Object> resolved = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                resolved.add(resolveValue(list.get(i), path + "[" + i + "]"));
            }
            return resolved;
        }
        return value;
    }

    // ------------------------------------------------------------------ shared files

    private Map<String, ConnectionDefinition> loadConnections(Map<String, Object> envOverrides, Problems problems) {
        Map<String, Object> raw = readMap("connections.json", problems);
        for (String name : envOverrides.keySet()) {
            if (!raw.containsKey(name)) {
                problems.add("environments/" + environment + ".json", "overrides unknown connection '" + name + "'");
            }
        }
        Map<String, ConnectionDefinition> connections = new LinkedHashMap<>();
        raw.forEach((name, value) -> {
            try {
                Map<String, Object> merged = resolvePlaceholders(
                        DeepMerge.merge(asMap(value), asMap(envOverrides.get(name))), "");
                ConnectionDefinition.Json json = ConfigMapper.convert(merged, ConnectionDefinition.Json.class);
                connections.put(name, new ConnectionDefinition(name, json.type(), json.description(), json.config(),
                        json.circuitBreaker()));
            } catch (IllegalArgumentException ex) {
                problems.add("connections.json (connection '" + name + "')", ex.getMessage());
            }
        });
        return connections;
    }

    private Map<String, JobTypeDefinition> loadJobTypes(Problems problems) {
        Map<String, JobTypeDefinition> jobTypes = new LinkedHashMap<>();
        readMap("job_types.json", problems).forEach((name, value) -> {
            try {
                jobTypes.put(name, ConfigMapper.convert(value, JobTypeDefinition.class));
            } catch (IllegalArgumentException ex) {
                problems.add("job_types.json (type '" + name + "')", ex.getMessage());
            }
        });
        return jobTypes;
    }

    // ------------------------------------------------------------------ reading JSON

    private List<Resource> jobFiles(Problems problems) {
        if (!resources.getResource(location + "jobs/").exists()) {
            log.info("No job definitions: {}jobs/ does not exist", location);
            return List.of();
        }
        try {
            List<Resource> files = new ArrayList<>(Arrays.asList(resources.getResources(location + "jobs/*.json")));
            files.sort(Comparator.comparing(r -> String.valueOf(r.getFilename())));
            return files;
        } catch (IOException ex) {
            problems.add(location + "jobs/", "cannot list job files: " + ex.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> readMap(String relative, Problems problems) {
        Resource resource = resources.getResource(location + relative);
        return resource.exists() ? read(resource, relative, problems) : Map.of();
    }

    private static Map<String, Object> read(Resource resource, String name, Problems problems) {
        try (InputStream in = resource.getInputStream()) {
            Object parsed = JSON.readValue(in, Object.class);
            if (parsed == null) {
                return Map.of();
            }
            if (!(parsed instanceof Map<?, ?> map)) {
                problems.add(name, "must be a JSON object");
                return Map.of();
            }
            return asMap(map);
        } catch (IOException | RuntimeException ex) {
            problems.add(name, "cannot read: " + ex.getMessage());
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static Map<String, Object> section(Map<String, Object> file, String key) {
        return asMap(file.get(key));
    }

    private static final class Problems {
        private final List<String> list = new ArrayList<>();

        void add(String where, String problem) {
            list.add(where + ": " + problem);
        }

        void throwIfAny() {
            if (!list.isEmpty()) {
                throw new DefinitionException(list);
            }
        }
    }
}
