package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.definition.ConfigMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * Built-in value transforms for a mapping's {@code transform}. Each takes a non-null value and
 * returns the new value (null allowed); it throws IllegalArgumentException if the value can't be
 * converted, which rejects the record.
 */
final class Transforms {

    private static final Map<String, UnaryOperator<Object>> BUILT_IN = new TreeMap<>(Map.of(
            "strip", value -> value instanceof String s ? s.strip() : value,
            "lower", value -> value instanceof String s ? s.toLowerCase(Locale.ROOT) : value,
            "upper", value -> value instanceof String s ? s.toUpperCase(Locale.ROOT) : value,
            "none_if_empty", Transforms::noneIfEmpty,
            "string", value -> value instanceof Map || value instanceof Collection ? json(value) : String.valueOf(value),
            "int", Transforms::toLong,
            "decimal", Transforms::toDecimal,
            "bool", Transforms::toBoolean,
            "json", Transforms::json,
            "timestamp", Transforms::toTimestamp));

    private Transforms() {
    }

    static Set<String> names() {
        return BUILT_IN.keySet();
    }

    /** @throws IllegalArgumentException for an unknown name */
    static UnaryOperator<Object> get(String name) {
        UnaryOperator<Object> transform = BUILT_IN.get(name);
        if (transform == null) {
            throw new IllegalArgumentException("unknown transform '" + name + "' (available: " + names() + ")");
        }
        return transform;
    }

    private static Object noneIfEmpty(Object value) {
        if (value instanceof String s && s.isBlank()) {
            return null;
        }
        if (value instanceof Collection<?> c && c.isEmpty() || value instanceof Map<?, ?> m && m.isEmpty()) {
            return null;
        }
        return value;
    }

    private static Object toLong(Object value) {
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return ((Number) value).longValue();
        }
        try {
            if (value instanceof Number number) {
                return new BigDecimal(number.toString()).longValueExact();
            }
            if (value instanceof String s) {
                return new BigDecimal(s.strip()).longValueExact();
            }
        } catch (ArithmeticException | NumberFormatException ex) {
            // fall through
        }
        throw cannot(value, "int");
    }

    private static Object toDecimal(Object value) {
        try {
            if (value instanceof Number || value instanceof String) {
                return new BigDecimal(value.toString().strip());
            }
        } catch (NumberFormatException ex) {
            // fall through
        }
        throw cannot(value, "decimal");
    }

    private static Object toBoolean(Object value) {
        if (value instanceof Boolean) {
            return value;
        }
        if (value instanceof Number n && (n.intValue() == 0 || n.intValue() == 1) && n.doubleValue() == n.intValue()) {
            return n.intValue() == 1;
        }
        if (value instanceof String s) {
            switch (s.strip().toLowerCase(Locale.ROOT)) {
                case "true", "yes", "y", "1" -> {
                    return true;
                }
                case "false", "no", "n", "0" -> {
                    return false;
                }
                default -> {
                }
            }
        }
        throw cannot(value, "bool");
    }

    /** ISO-8601 text to OffsetDateTime (UTC if the text has no offset; a date alone means midnight UTC). */
    private static Object toTimestamp(Object value) {
        if (!(value instanceof String s)) {
            throw cannot(value, "timestamp");
        }
        String text = s.strip();
        try {
            return OffsetDateTime.parse(text);
        } catch (DateTimeParseException ignored) {
            // try the next form
        }
        try {
            return Instant.parse(text).atOffset(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // try the next form
        }
        try {
            return java.time.LocalDateTime.parse(text).atOffset(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // try the next form
        }
        try {
            return LocalDate.parse(text).atStartOfDay().atOffset(ZoneOffset.UTC);
        } catch (DateTimeParseException ex) {
            throw cannot(value, "timestamp");
        }
    }

    private static String json(Object value) {
        return ConfigMapper.mapper().writeValueAsString(value);
    }

    /**
     * Describes the value by its kind and size, never its content: the message goes to logs, the
     * write log and notification emails, and the value may be personal data.
     */
    private static IllegalArgumentException cannot(Object value, String type) {
        return new IllegalArgumentException("cannot convert " + io.github.sarkarn.kheya.util.Values.describe(value) + " to " + type);
    }
}
