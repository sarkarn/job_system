package io.github.sarkarn.kheya.definition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code {{param.name}}} in a pipeline job's source and destination options, replaced by the run's
 * parameter when the run starts. Allowed only where a value cannot change what is run against the
 * database: a REST connection's path, params, headers and body, and a file connection's path.
 * Never in SQL options such as table or query.
 */
public final class ParamTemplates {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{param\\.([A-Za-z][A-Za-z0-9_]*)}}");

    /** Connection type → the option keys that may hold {@code {{param.x}}}. */
    private static final Map<String, Set<String>> ALLOWED = Map.of(
            "rest_api", Set.of("path", "params", "headers", "body"),
            "file", Set.of("path"));

    private ParamTemplates() {
    }

    /** Whether the options use any {@code {{param.x}}}. */
    public static boolean used(Map<String, Object> options) {
        return !names(options).isEmpty();
    }

    /**
     * @throws IllegalArgumentException if a placeholder is somewhere it may not be, or names a
     *                                  parameter the job does not declare
     */
    static void check(String side, String connectionType, Map<String, Object> options, Set<String> declared) {
        if (options == null) {
            return;
        }
        Set<String> allowed = ALLOWED.getOrDefault(connectionType, Set.of());
        options.forEach((key, value) -> {
            Set<String> used = names(value);
            if (used.isEmpty()) {
                return;
            }
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException(side + "." + key + ": {{param.x}} is not allowed here"
                        + (allowed.isEmpty() ? " (a " + connectionType + " connection takes none)"
                        : " (a " + connectionType + " connection takes it only in " + new TreeSet<>(allowed) + ")"));
            }
            Set<String> undeclared = new TreeSet<>(used);
            undeclared.removeAll(declared);
            if (!undeclared.isEmpty()) {
                throw new IllegalArgumentException(side + "." + key + ": {{param.x}} names undeclared parameter(s) "
                        + undeclared);
            }
        });
    }

    /** As {@link #apply(String, Map, Map)} for options whose connection type is not known: no value is encoded. */
    public static Map<String, Object> apply(Map<String, Object> options, Map<String, Object> parameters) {
        return apply(null, options, parameters);
    }

    /**
     * The options with every {@code {{param.x}}} replaced; a placeholder alone keeps its value's type.
     * In a path a value cannot change where the job reads or writes: in a REST path it is encoded as
     * one path segment, and in a file path it may not hold a separator, {@code ..} or a glob character.
     *
     * @throws IllegalArgumentException if a file path's value holds such a character (the value is not quoted)
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> apply(String connectionType, Map<String, Object> options,
                                            Map<String, Object> parameters) {
        if (options == null) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        options.forEach((key, item) -> copy.put(key, "path".equals(key)
                ? replace(item, parameters, pathValue(connectionType))
                : replace(item, parameters, null)));
        return copy;
    }

    /** How a value goes into a path: null to leave it as it is. */
    private static PathValue pathValue(String connectionType) {
        return switch (connectionType == null ? "" : connectionType) {
            case "rest_api" -> (name, value) -> org.springframework.web.util.UriUtils.encodePathSegment(value,
                    java.nio.charset.StandardCharsets.UTF_8);
            case "file" -> (name, value) -> {
                if (value.contains("/") || value.contains("\\") || value.contains("..")
                        || value.chars().anyMatch(c -> "*?[]{}".indexOf(c) >= 0)) {
                    throw new IllegalArgumentException("Parameter '" + name + "' cannot go into a file path: its value"
                            + " holds a path separator, '..' or a glob character (* ? [ ] { })");
                }
                return value;
            };
            default -> null;
        };
    }

    @FunctionalInterface
    private interface PathValue {
        String apply(String parameter, String value);
    }

    private static Object replace(Object value, Map<String, Object> parameters, PathValue path) {
        return switch (value) {
            case Map<?, ?> map -> {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((key, item) -> copy.put((String) key, replace(item, parameters, path)));
                yield copy;
            }
            case List<?> list -> {
                List<Object> copy = new ArrayList<>();
                list.forEach(item -> copy.add(replace(item, parameters, path)));
                yield copy;
            }
            case String text -> {
                Matcher whole = PLACEHOLDER.matcher(text);
                if (whole.matches() && path == null) {
                    yield parameters.get(whole.group(1));
                }
                Matcher matcher = PLACEHOLDER.matcher(text);
                StringBuilder out = new StringBuilder();
                while (matcher.find()) {
                    Object replacement = parameters.get(matcher.group(1));
                    String inserted = replacement == null ? "" : replacement.toString();
                    if (path != null) {
                        inserted = path.apply(matcher.group(1), inserted);
                    }
                    matcher.appendReplacement(out, Matcher.quoteReplacement(inserted));
                }
                matcher.appendTail(out);
                yield out.toString();
            }
            case null, default -> value;
        };
    }

    private static Set<String> names(Object value) {
        Set<String> names = new TreeSet<>();
        collect(value, names);
        return names;
    }

    private static void collect(Object value, Set<String> names) {
        switch (value) {
            case Map<?, ?> map -> map.values().forEach(item -> collect(item, names));
            case List<?> list -> list.forEach(item -> collect(item, names));
            case String text -> {
                Matcher matcher = PLACEHOLDER.matcher(text);
                while (matcher.find()) {
                    names.add(matcher.group(1));
                }
            }
            case null, default -> {
            }
        }
    }
}
