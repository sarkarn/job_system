package com.nns.job.system.definition;

import com.nns.job.system.connector.ConnectorRegistry;
import com.nns.job.system.connector.DestinationBinding;
import com.nns.job.system.connector.DestinationConnector;
import com.nns.job.system.connector.SourceBinding;
import com.nns.job.system.connector.SourceConnector;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.PropertyResolver;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

/**
 * Loads pipeline job definitions from a folder (classpath or file system):
 *
 * <pre>
 *   connections.yml            name → {type, description, config}
 *   templates.yml              name → a partial job (optional)
 *   job-types.yml              TYPE → {source, destination, defaultTemplate, description} (optional)
 *   jobs/*.yml                 one job per file
 *   environments/&lt;env&gt;.yml    {connections: {name: overrides}, jobs: {jobCode: overrides}} (optional)
 * </pre>
 *
 * A job is built by deep-merging, later wins: its templates → its job file → the environment's
 * overrides for it. Its templates are its own {@code templates} list if it has one, otherwise
 * its job type's {@code defaultTemplate}. Its job type is {@code jobType} if set, otherwise the
 * type in job-types.yml matching (source connection type, destination connection type).
 * {@code ${...}} placeholders in any string are resolved from the Spring environment.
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

    public DefinitionLoader(ResourcePatternResolver resources, String location, String environment,
                            PropertyResolver placeholders, ConnectorRegistry connectors) {
        this.resources = resources;
        this.location = location.endsWith("/") ? location : location + "/";
        this.environment = environment;
        this.placeholders = placeholders;
        this.connectors = connectors;
    }

    public List<ResolvedJob> load() {
        Problems problems = new Problems();

        Map<String, Object> envFile = readMap("environments/" + environment + ".yml", problems);
        Set<String> unknownEnvKeys = new TreeSet<>(envFile.keySet());
        unknownEnvKeys.removeAll(Set.of("connections", "jobs"));
        if (!unknownEnvKeys.isEmpty()) {
            problems.add("environments/" + environment + ".yml", "unknown top-level keys " + unknownEnvKeys
                    + " (allowed: connections, jobs)");
        }

        Map<String, ConnectionDefinition> connections = loadConnections(section(envFile, "connections"), problems);
        Map<String, Object> templates = readMap("templates.yml", problems);
        Map<String, JobTypeDefinition> jobTypes = loadJobTypes(problems);
        Map<String, Object> envJobs = section(envFile, "jobs");

        List<ResolvedJob> jobs = new ArrayList<>();
        Map<String, String> fileOfCode = new HashMap<>();
        for (Resource resource : jobFiles(problems)) {
            String file = "jobs/" + resource.getFilename();
            Map<String, Object> raw = read(resource, file, problems);
            if (raw.isEmpty()) {
                continue;
            }
            String code = raw.get("jobCode") instanceof String s ? s : null;
            String where = code == null ? file : file + " (job '" + code + "')";
            if (code != null && fileOfCode.putIfAbsent(code, file) != null) {
                problems.add(where, "jobCode is also used by " + fileOfCode.get(code));
                continue;
            }
            try {
                jobs.add(resolve(raw, file, asMap(envJobs.get(code)), templates, jobTypes, connections));
            } catch (IllegalArgumentException ex) {
                problems.add(where, ex.getMessage());
            }
        }
        for (String code : envJobs.keySet()) {
            if (!fileOfCode.containsKey(code)) {
                problems.add("environments/" + environment + ".yml", "overrides unknown job '" + code + "'");
            }
        }

        problems.throwIfAny();
        log.info("Loaded {} pipeline job definition(s) from {} for environment '{}'", jobs.size(), location, environment);
        return jobs;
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
                throw new IllegalArgumentException("templates: unknown template '" + template + "'");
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
            throw new IllegalArgumentException("unknown connection '" + missing + "'");
        }
        if (jobType == null) {
            jobType = jobType(Map.of(), source, destination, jobTypes);
        }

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
                    + "' (defined: " + new TreeSet<>(connections.keySet()) + ")");
        }
        return connection;
    }

    private static String jobType(Map<String, Object> job, ConnectionDefinition source, ConnectionDefinition destination,
                                  Map<String, JobTypeDefinition> jobTypes) {
        if (job.get("jobType") instanceof String declared) {
            if (!jobTypes.isEmpty() && !jobTypes.containsKey(declared)) {
                throw new IllegalArgumentException("jobType: unknown job type '" + declared + "' (defined: "
                        + new TreeSet<>(jobTypes.keySet()) + ")");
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
        Map<String, Object> raw = readMap("connections.yml", problems);
        for (String name : envOverrides.keySet()) {
            if (!raw.containsKey(name)) {
                problems.add("environments/" + environment + ".yml", "overrides unknown connection '" + name + "'");
            }
        }
        Map<String, ConnectionDefinition> connections = new LinkedHashMap<>();
        raw.forEach((name, value) -> {
            try {
                Map<String, Object> merged = resolvePlaceholders(
                        DeepMerge.merge(asMap(value), asMap(envOverrides.get(name))), "");
                ConnectionDefinition.Yaml yaml = ConfigMapper.convert(merged, ConnectionDefinition.Yaml.class);
                connections.put(name, new ConnectionDefinition(name, yaml.type(), yaml.description(), yaml.config(),
                        yaml.circuitBreaker()));
            } catch (IllegalArgumentException ex) {
                problems.add("connections.yml (connection '" + name + "')", ex.getMessage());
            }
        });
        return connections;
    }

    private Map<String, JobTypeDefinition> loadJobTypes(Problems problems) {
        Map<String, JobTypeDefinition> jobTypes = new LinkedHashMap<>();
        readMap("job-types.yml", problems).forEach((name, value) -> {
            try {
                jobTypes.put(name, ConfigMapper.convert(value, JobTypeDefinition.class));
            } catch (IllegalArgumentException ex) {
                problems.add("job-types.yml (type '" + name + "')", ex.getMessage());
            }
        });
        return jobTypes;
    }

    // ------------------------------------------------------------------ reading YAML

    private List<Resource> jobFiles(Problems problems) {
        if (!resources.getResource(location + "jobs/").exists()) {
            log.info("No pipeline job definitions: {}jobs/ does not exist", location);
            return List.of();
        }
        try {
            List<Resource> files = new ArrayList<>(Arrays.asList(resources.getResources(location + "jobs/*.yml")));
            files.addAll(Arrays.asList(resources.getResources(location + "jobs/*.yaml")));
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
            Object parsed = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            if (parsed == null) {
                return Map.of();
            }
            if (!(parsed instanceof Map<?, ?> map) || !map.keySet().stream().allMatch(String.class::isInstance)) {
                problems.add(name, "must be a YAML mapping with text keys");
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
