package io.github.sarkarn.kheya.connector;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.Locale;

/**
 * How watermark values are compared. Values are stored as text; {@link #compare} parses them,
 * so "2026-01-02T00:00:00Z" and "2026-01-02T01:00:00+01:00" are equal as timestamps.
 */
public enum WatermarkType {
    /** ISO-8601 date-times; without an offset they are taken as UTC. A plain date is its start (UTC). */
    TIMESTAMP,
    /** Integers or decimals. */
    NUMBER,
    /** Compared as text. */
    STRING;

    public static WatermarkType of(String name) {
        try {
            return valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("type must be timestamp, number or string; was '" + name + "'");
        }
    }

    /** Longest watermark that can be stored (JOB_INSTANCE.NEW_WATERMARK). */
    public static final int MAX_LENGTH = 100;

    /**
     * The text to store for a value taken from a record, or {@code null} if the value is missing,
     * does not parse as this type, or is longer than {@link #MAX_LENGTH}.
     */
    public String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = switch (value) {
            case Instant instant -> instant.toString();
            case OffsetDateTime time -> time.toInstant().toString();
            case ZonedDateTime time -> time.toInstant().toString();
            case LocalDateTime time -> time.toInstant(ZoneOffset.UTC).toString();
            case BigDecimal number -> number.toPlainString();
            default -> value.toString();
        };
        if (text.isBlank() || text.length() > MAX_LENGTH) {
            return null;
        }
        try {
            key(text);
            return text;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** Checks a value from config (incremental.initial, an override). */
    public String parse(String text, String what) {
        if (text.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(what + " is longer than " + MAX_LENGTH + " characters");
        }
        try {
            key(text);
            return text;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException(what + " '" + text + "' is not a valid " + name().toLowerCase(Locale.ROOT));
        }
    }

    public int compare(String a, String b) {
        return switch (this) {
            case TIMESTAMP -> ((Instant) key(a)).compareTo((Instant) key(b));
            case NUMBER -> ((BigDecimal) key(a)).compareTo((BigDecimal) key(b));
            case STRING -> a.compareTo(b);
        };
    }

    /** The larger of two values; either may be {@code null}. */
    public String max(String a, String b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return compare(a, b) >= 0 ? a : b;
    }

    private Object key(String text) {
        return switch (this) {
            case TIMESTAMP -> instant(text.trim());
            case NUMBER -> new BigDecimal(text.trim());
            case STRING -> text;
        };
    }

    private static Instant instant(String text) {
        try {
            TemporalAccessor parsed = java.time.format.DateTimeFormatter.ISO_DATE_TIME.parseBest(text,
                    OffsetDateTime::from, LocalDateTime::from);
            return parsed instanceof OffsetDateTime time ? time.toInstant() : ((LocalDateTime) parsed).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ex) {
            return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant();
        }
    }
}
