package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The parameters a job declares, and how a run's given values become its parameters: each given
 * value is checked against its declaration, and missing ones take their default.
 */
public record JobParameters(Map<String, ParameterDefinition> declared) {

    public static final JobParameters NONE = new JobParameters(Map.of());

    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,49}");

    public JobParameters {
        declared = declared == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(declared));
        for (Map.Entry<String, ParameterDefinition> entry : declared.entrySet()) {
            if (!NAME.matcher(entry.getKey()).matches()) {
                throw new IllegalArgumentException("parameters: '" + entry.getKey() + "' is not a valid name (a letter,"
                        + " then letters, digits or '_', at most 50)");
            }
            if (entry.getValue() == null) {
                throw new IllegalArgumentException("parameters." + entry.getKey() + " is empty");
            }
        }
    }

    public boolean isEmpty() {
        return declared.isEmpty();
    }

    /** The names of the parameters that must be given. */
    public java.util.Set<String> required() {
        java.util.Set<String> names = new TreeSet<>();
        declared.forEach((name, definition) -> {
            if (definition.required()) {
                names.add(name);
            }
        });
        return names;
    }

    /**
     * The run's parameters: the given values, checked, and the defaults of the others; null for
     * a job that declares none.
     *
     * @throws InvalidRunRequestException naming the parameter that is missing, unknown or wrong
     */
    public Map<String, Object> resolve(Map<String, Object> given) {
        Map<String, Object> values = given == null ? Map.of() : given;
        if (declared.isEmpty()) {
            if (!values.isEmpty()) {
                throw new InvalidRunRequestException("This job takes no parameters; given " + new TreeSet<>(values.keySet()));
            }
            return null;
        }
        java.util.Set<String> unknown = new TreeSet<>(values.keySet());
        unknown.removeAll(declared.keySet());
        if (!unknown.isEmpty()) {
            throw new InvalidRunRequestException("Unknown parameter(s) " + unknown + "; this job takes " + declared.keySet());
        }
        Map<String, Object> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, ParameterDefinition> entry : declared.entrySet()) {
            String name = entry.getKey();
            ParameterDefinition definition = entry.getValue();
            Object value = values.get(name);
            if (value == null) {
                if (definition.required()) {
                    throw new InvalidRunRequestException("Parameter '" + name + "' is required");
                }
                resolved.put(name, definition.defaultValue());
            } else {
                try {
                    resolved.put(name, definition.accept(name, value));
                } catch (IllegalArgumentException ex) {
                    throw new InvalidRunRequestException("Parameter " + ex.getMessage());
                }
            }
        }
        return resolved;
    }
}
