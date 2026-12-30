package io.github.sarkarn.kheya.core;

import org.springframework.scheduling.support.CronExpression;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * When a job runs by itself.
 *
 * <pre>
 * "schedule": {
 *   "cron": "0 0 2 * * *",                 Spring cron: second minute hour day month weekday
 *   "timeZone": "Europe/London",           the cron's time zone (default UTC)
 *   "enabled": true,                       false switches the schedule off (the job can still be started)
 *   "enabledEnvironments": ["dev", "prod"] the job runs on its schedule only here; empty means nowhere
 *   "catchUp": true,                       at startup, run a slot missed while no node was running (default false)
 *   "catchUpWindow": "P1D"                 how far back a missed slot is looked for (ISO-8601 duration)
 * }
 * </pre>
 */
public record JobSchedule(String cron, Boolean enabled, List<String> enabledEnvironments, String timeZone,
                          Boolean catchUp, String catchUpWindow) {

    /** Missed slots are looked for at most this many cron steps back, so a cron firing every second stays cheap. */
    static final int MAX_STEPS = 100_000;

    public JobSchedule(String cron, List<String> enabledEnvironments) {
        this(cron, true, enabledEnvironments);
    }

    public JobSchedule(String cron, Boolean enabled, List<String> enabledEnvironments) {
        this(cron, enabled, enabledEnvironments, null, null, null);
    }

    public JobSchedule {
        enabled = enabled == null || enabled;
        if (cron == null || cron.isBlank()) {
            throw new IllegalArgumentException("schedule.cron is required");
        }
        try {
            CronExpression.parse(cron);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("schedule.cron '" + cron + "' is not valid: " + ex.getMessage(), ex);
        }
        enabledEnvironments = enabledEnvironments == null ? List.of() : List.copyOf(enabledEnvironments);
        timeZone = timeZone == null || timeZone.isBlank() ? "UTC" : timeZone;
        try {
            ZoneId.of(timeZone);
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException("schedule.timeZone: unknown time zone '" + timeZone
                    + "' (use an IANA name such as Europe/London)", ex);
        }
        catchUp = catchUp != null && catchUp;
        if (catchUpWindow != null && !catchUp) {
            throw new IllegalArgumentException("schedule.catchUpWindow is only used with \"catchUp\": true");
        }
        if (catchUp) {
            catchUpWindow = catchUpWindow == null ? "P1D" : catchUpWindow;
            Duration window;
            try {
                window = Duration.parse(catchUpWindow);
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException("schedule.catchUpWindow '" + catchUpWindow
                        + "' is not an ISO-8601 duration such as P1D or PT6H", ex);
            }
            if (window.isZero() || window.isNegative()) {
                throw new IllegalArgumentException("schedule.catchUpWindow must be positive, was " + catchUpWindow);
            }
        }
    }

    public boolean enabledIn(String environment) {
        return enabled && enabledEnvironments.contains(environment);
    }

    public ZoneId zone() {
        return ZoneId.of(timeZone);
    }

    /**
     * The latest slot at or before {@code now} and within the catch-up window, or {@code null} if
     * there is none (or the schedule does not catch up).
     */
    public Instant latestSlot(Instant now) {
        if (!catchUp) {
            return null;
        }
        CronExpression expression = CronExpression.parse(cron);
        ZonedDateTime cursor = now.minus(Duration.parse(catchUpWindow)).atZone(zone());
        Instant latest = null;
        for (int step = 0; step < MAX_STEPS; step++) {
            ZonedDateTime next = expression.next(cursor);
            if (next == null || next.toInstant().isAfter(now)) {
                break;
            }
            latest = next.toInstant();
            cursor = next;
        }
        return latest;
    }
}
