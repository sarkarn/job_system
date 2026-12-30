package io.github.sarkarn.kheya.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A job started when a run ends (onSuccess, onPartial, onFailure): written as its name, or as
 * {@code {"job": "load_marts", "parameters": {"region": "{{param.region}}"}}} to pass parameters.
 * {@code {{param.name}}} takes the ending run's parameter: alone, the value keeps its type; inside
 * other text, it is written as text.
 */
public record ChainTarget(String job, Map<String, Object> parameters) {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{param\\.([A-Za-z][A-Za-z0-9_]*)}}");

    public ChainTarget {
        if (job == null || job.isBlank()) {
            throw new IllegalArgumentException("holds an empty job name");
        }
        parameters = parameters == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
    }

    /** A chain entry as written in a job file: a job name, or {"job", "parameters"}. */
    @SuppressWarnings("unchecked")
    static ChainTarget parse(Object entry) {
        if (entry instanceof String name) {
            return new ChainTarget(name, null);
        }
        if (entry instanceof ChainTarget target) {
            return target;
        }
        if (entry instanceof Map<?, ?> map) {
            java.util.Set<Object> unknown = new java.util.HashSet<>(map.keySet());
            unknown.removeAll(java.util.Set.of("job", "parameters"));
            if (!unknown.isEmpty()) {
                throw new IllegalArgumentException("has unknown field(s) " + unknown + " (allowed: job, parameters)");
            }
            if (!(map.get("job") instanceof String name)) {
                throw new IllegalArgumentException("holds an entry without \"job\"");
            }
            Object parameters = map.get("parameters");
            if (parameters != null && !(parameters instanceof Map)) {
                throw new IllegalArgumentException("parameters of job '" + name + "' must be an object");
            }
            return new ChainTarget(name, (Map<String, Object>) parameters);
        }
        throw new IllegalArgumentException("entries must be a job name or {\"job\": ..., \"parameters\": {...}}");
    }

    /** The names of the ending run's parameters this target refers to. */
    public java.util.Set<String> referencedParameters() {
        java.util.Set<String> names = new java.util.TreeSet<>();
        for (Object value : parameters.values()) {
            if (value instanceof String text) {
                Matcher matcher = PLACEHOLDER.matcher(text);
                while (matcher.find()) {
                    names.add(matcher.group(1));
                }
            }
        }
        return names;
    }

    /** The parameters to start the target with, {@code {{param.x}}} taken from the ending run's. */
    public Map<String, Object> parametersFor(Map<String, Object> runParameters) {
        Map<String, Object> source = runParameters == null ? Map.of() : runParameters;
        Map<String, Object> resolved = new LinkedHashMap<>();
        parameters.forEach((name, value) -> {
            if (value instanceof String text) {
                Matcher whole = PLACEHOLDER.matcher(text);
                if (whole.matches()) {
                    resolved.put(name, source.get(whole.group(1)));
                    return;
                }
                Matcher matcher = PLACEHOLDER.matcher(text);
                StringBuilder out = new StringBuilder();
                while (matcher.find()) {
                    Object replacement = source.get(matcher.group(1));
                    matcher.appendReplacement(out, Matcher.quoteReplacement(replacement == null ? "" : replacement.toString()));
                }
                matcher.appendTail(out);
                resolved.put(name, out.toString());
            } else {
                resolved.put(name, value);
            }
        });
        return resolved;
    }

    static List<ChainTarget> list(String field, List<?> entries) {
        if (entries == null) {
            return List.of();
        }
        List<ChainTarget> targets = new java.util.ArrayList<>();
        for (Object entry : entries) {
            ChainTarget target;
            try {
                target = parse(entry);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(field + " " + ex.getMessage());
            }
            if (targets.stream().anyMatch(t -> t.job().equals(target.job()))) {
                throw new IllegalArgumentException(field + " names job '" + target.job() + "' twice");
            }
            targets.add(target);
        }
        return List.copyOf(targets);
    }
}
