package io.github.sarkarn.kheya.core;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A parameter a job takes, as declared in its file:
 * {@code "region": {"type": "string", "allowed": ["EU", "US"], "default": "EU", "description": "..."}}.
 * A parameter is either required or has a default, not both. Parameters must not carry secrets:
 * they are stored on the run and shown by the API.
 *
 * @param type    string, int, decimal, bool, date (2026-01-31) or timestamp (2026-01-31T02:00:00Z)
 * @param allowed the only values accepted; none means any value of the type
 */
public record ParameterDefinition(String type, Boolean required, @JsonProperty("default") Object defaultValue,
                                  List<Object> allowed, String description) {

    static final Set<String> TYPES = Set.of("string", "int", "decimal", "bool", "date", "timestamp");

    public ParameterDefinition {
        if (type == null || !TYPES.contains(type)) {
            throw new IllegalArgumentException("type must be one of string, int, decimal, bool, date or timestamp");
        }
        required = required != null && required;
        if (required == (defaultValue != null)) {
            throw new IllegalArgumentException(required ? "a required parameter has no default"
                    : "needs \"required\": true or a default");
        }
        if (allowed != null) {
            List<Object> parsed = new ArrayList<>();
            for (Object value : allowed) {
                parsed.add(parse(type, value, "allowed"));
            }
            allowed = List.copyOf(parsed);
        }
        if (defaultValue != null) {
            defaultValue = parse(type, defaultValue, "default");
            if (allowed != null && !allowed.contains(defaultValue)) {
                throw new IllegalArgumentException("default is not one of the allowed values");
            }
        }
    }

    /**
     * The value given for this parameter, as stored on the run: a string, a whole number, a
     * decimal, a boolean, or a date or timestamp as ISO-8601 text.
     *
     * @throws IllegalArgumentException naming the problem, never the value
     */
    Object accept(String name, Object value) {
        Object parsed = parse(type, value, name);
        if (allowed != null && !allowed.contains(parsed)) {
            throw new IllegalArgumentException(name + " must be one of " + allowed);
        }
        return parsed;
    }

    private static Object parse(String type, Object value, String name) {
        try {
            Object parsed = switch (type) {
                case "string" -> value instanceof String s ? s : null;
                case "int" -> value instanceof Integer || value instanceof Long ? ((Number) value).longValue()
                        : value instanceof BigDecimal d ? d.longValueExact()
                        : value instanceof String s ? Long.parseLong(s.trim()) : null;
                case "decimal" -> value instanceof Number n ? new BigDecimal(n.toString()).stripTrailingZeros()
                        : value instanceof String s ? new BigDecimal(s.trim()).stripTrailingZeros() : null;
                case "bool" -> value instanceof Boolean b ? b
                        : "true".equals(value) ? Boolean.TRUE : "false".equals(value) ? Boolean.FALSE : null;
                case "date" -> value instanceof String s ? LocalDate.parse(s.trim()).toString() : null;
                case "timestamp" -> value instanceof String s ? Instant.parse(s.trim()).toString() : null;
                default -> null;
            };
            if (parsed == null) {
                throw new IllegalArgumentException(name + " must be a " + describe(type) + ", was " + kind(value));
            }
            return parsed;
        } catch (NumberFormatException | ArithmeticException | DateTimeParseException ex) {
            throw new IllegalArgumentException(name + " must be a " + describe(type) + ", was text that is not one");
        }
    }

    private static String describe(String type) {
        return switch (type) {
            case "int" -> "whole number";
            case "decimal" -> "number";
            case "bool" -> "boolean (true or false)";
            case "date" -> "date such as 2026-01-31";
            case "timestamp" -> "timestamp such as 2026-01-31T02:00:00Z";
            default -> "string";
        };
    }

    /** What was given, by kind only: values are never echoed. */
    private static String kind(Object value) {
        return value == null ? "null" : value instanceof String ? "text" : value instanceof Number ? "a number"
                : value instanceof Boolean ? "a boolean" : value instanceof java.util.Map ? "an object"
                : value instanceof java.util.List ? "a list" : "a " + value.getClass().getSimpleName();
    }
}
