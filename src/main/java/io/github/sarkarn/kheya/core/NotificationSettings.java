package io.github.sarkarn.kheya.core;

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
 *   }]
 * }
 * </pre>
 *
 * At least one of {@code to} and {@code webhooks} is needed. Dry runs never notify.
 */
public record NotificationSettings(List<String> on, List<String> to, String subject, List<Webhook> webhooks) {

    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+");
    private static final List<String> STATUSES = List.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED");

    public NotificationSettings(List<String> on, List<String> to, String subject) {
        this(on, to, subject, null);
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
    }

    /** Whether a run ending with this status is emailed. */
    public boolean notifiesOn(RunStatus status) {
        return !to.isEmpty() && on.contains(status.name());
    }

    /**
     * A URL that is sent a JSON POST about the job's runs.
     *
     * @param on      events: STARTED, a run status (SUCCEEDED, PARTIAL, FAILED, CANCELLED), or LAUNCH_FAILED
     *                (an automatic start that could not happen)
     * @param headers sent with each request; a value is a string or a secret reference {@code {"secret": "name"}}
     */
    public record Webhook(String url, List<String> on, Map<String, Object> headers) {

        public static final String STARTED = "STARTED";
        public static final String LAUNCH_FAILED = "LAUNCH_FAILED";
        private static final List<String> EVENTS = List.of(STARTED, "SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED",
                LAUNCH_FAILED);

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
