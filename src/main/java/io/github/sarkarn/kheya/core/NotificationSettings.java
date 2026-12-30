package io.github.sarkarn.kheya.core;

import java.time.Duration;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Who hears about a job's runs, and when.
 *
 * <pre>
 * "notification": {
 *   "on": ["PARTIAL", "FAILED"],         run statuses that send an email (default: PARTIAL, FAILED)
 *   "to": ["data-owners@example.com"],   email recipients
 *   "subject": "Customer load",          optional; the job name is used otherwise
 *   "webhooks": [{
 *     "url": "https://hooks.example.com/runs",
 *     "on": ["STARTED", "FAILED", "LAUNCH_FAILED"],  default: PARTIAL, FAILED, LAUNCH_FAILED
 *     "headers": {"Authorization": {"secret": "hook-token"}}
 *   }],
 *   "alertAfter": 3,                     alert only after 3 runs in a row ended FAILED or PARTIAL (default 1)
 *   "quietFor": "PT6H"                   after an alert, send no other alert for the job for 6 hours
 * }
 * </pre>
 *
 * At least one of {@code to} and {@code webhooks} is needed. Dry runs never notify.
 *
 * <p>{@code alertAfter} and {@code quietFor} hold back the FAILED and PARTIAL messages, by email and
 * webhook alike; other events are sent as listed. After an alert, the job's next SUCCEEDED run
 * sends one RECOVERED message, to every channel that lists RECOVERED, and, when the job sets
 * {@code alertAfter} or {@code quietFor}, to every channel that gets FAILED or PARTIAL messages.
 * The defaults send every failure, as without them.
 */
public record NotificationSettings(List<String> on, List<String> to, String subject, List<Webhook> webhooks,
                                   Integer alertAfter, String quietFor) {

    public static final String RECOVERED = "RECOVERED";

    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+");
    private static final List<String> STATUSES = List.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED", RECOVERED);

    public NotificationSettings(List<String> on, List<String> to, String subject) {
        this(on, to, subject, null);
    }

    public NotificationSettings(List<String> on, List<String> to, String subject, List<Webhook> webhooks) {
        this(on, to, subject, webhooks, null, null);
    }

    public NotificationSettings {
        on = on == null ? List.of("PARTIAL", "FAILED") : on.stream().map(s -> s.toUpperCase(Locale.ROOT)).toList();
        for (String status : on) {
            if (!STATUSES.contains(status)) {
                throw new IllegalArgumentException("notification.on: '" + status + "' is not one of " + String.join(", ", STATUSES));
            }
        }
        to = to == null ? List.of() : List.copyOf(to);
        webhooks = webhooks == null ? List.of() : List.copyOf(webhooks);
        if (to.isEmpty() && webhooks.isEmpty()) {
            throw new IllegalArgumentException("notification needs at least one address in \"to\" or one webhook");
        }
        for (String address : to) {
            if (address == null || !EMAIL.matcher(address).matches()) {
                throw new IllegalArgumentException("notification.to: '" + address + "' is not an email address");
            }
        }
        alertAfter = alertAfter == null ? 1 : alertAfter;
        if (alertAfter < 1) {
            throw new IllegalArgumentException("notification.alertAfter must be at least 1, was " + alertAfter);
        }
        if (quietFor != null) {
            Duration quiet;
            try {
                quiet = Duration.parse(quietFor);
            } catch (java.time.format.DateTimeParseException ex) {
                throw new IllegalArgumentException("notification.quietFor '" + quietFor
                        + "' is not an ISO-8601 duration such as PT6H", ex);
            }
            if (quiet.isNegative() || quiet.isZero()) {
                throw new IllegalArgumentException("notification.quietFor must be positive, was " + quietFor);
            }
        }
    }

    /** Whether alertAfter or quietFor hold back failure messages. */
    public boolean throttles() {
        return alertAfter > 1 || quietFor != null;
    }

    /** How long no other alert is sent after one; null for no quiet time. */
    public Duration quiet() {
        return quietFor == null ? null : Duration.parse(quietFor);
    }

    /** Whether a channel that lists these events is sent RECOVERED. */
    public boolean recoveredTo(List<String> events) {
        return events.contains(RECOVERED)
                || (throttles() && (events.contains("FAILED") || events.contains("PARTIAL")));
    }

    /** Whether any channel, email or webhook, takes this event. */
    public boolean sendsSomewhere(String event) {
        return (!to.isEmpty() && on.contains(event)) || webhooks.stream().anyMatch(webhook -> webhook.sendsOn(event));
    }

    /** Whether RECOVERED is emailed. */
    public boolean emailsRecovered() {
        return !to.isEmpty() && recoveredTo(on);
    }

    /** Whether a run ending with this status is emailed (FAILED and PARTIAL subject to alertAfter and quietFor). */
    public boolean notifiesOn(RunStatus status) {
        return !to.isEmpty() && on.contains(status.name());
    }

    /**
     * A URL that is sent a JSON POST about the job's runs.
     *
     * @param on      events: STARTED, a run status (SUCCEEDED, PARTIAL, FAILED, CANCELLED), LAUNCH_FAILED
     *                (an automatic start that could not happen), or RECOVERED (a success after an alert)
     * @param headers sent with each request; a value is a string or a secret reference {@code {"secret": "name"}}
     */
    public record Webhook(String url, List<String> on, Map<String, Object> headers) {

        public static final String STARTED = "STARTED";
        public static final String LAUNCH_FAILED = "LAUNCH_FAILED";
        private static final List<String> EVENTS = List.of(STARTED, "SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED",
                LAUNCH_FAILED, RECOVERED);

        public Webhook {
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("notification.webhooks: url is required");
            }
            try {
                URI uri = new URI(url);
                if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                        || uri.getHost() == null) {
                    throw new IllegalArgumentException("notification.webhooks: url must be an http or https URL with a host");
                }
            } catch (URISyntaxException ex) {
                throw new IllegalArgumentException("notification.webhooks: url is not a valid URL", ex);
            }
            on = on == null ? List.of("PARTIAL", "FAILED", LAUNCH_FAILED)
                    : on.stream().map(s -> s.toUpperCase(Locale.ROOT)).toList();
            for (String event : on) {
                if (!EVENTS.contains(event)) {
                    throw new IllegalArgumentException("notification.webhooks.on: '" + event + "' is not one of "
                            + String.join(", ", EVENTS));
                }
            }
            headers = headers == null ? Map.of() : new LinkedHashMap<>(headers);
            headers.forEach((name, value) -> {
                boolean secretRef = value instanceof Map<?, ?> map && map.size() == 1 && map.get("secret") instanceof String;
                if (!(value instanceof String) && !secretRef) {
                    throw new IllegalArgumentException("notification.webhooks.headers." + name
                            + " must be a string or {\"secret\": \"name\"}");
                }
            });
            headers = java.util.Collections.unmodifiableMap(headers);
        }

        public boolean sendsOn(String event) {
            return on.contains(event);
        }
    }
}
