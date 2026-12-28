package com.nns.job.system.core;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Who hears about a job's runs, and when.
 *
 * <pre>
 * notification:
 *   on: [PARTIAL, FAILED]        # run statuses that send a notification (default: PARTIAL, FAILED)
 *   to: [data-owners@example.com]
 *   subject: "Customer load"     # optional; the job name is used otherwise
 * </pre>
 *
 * Dry runs never send notifications.
 */
public record NotificationSettings(List<String> on, List<String> to, String subject) {

    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+");

    public NotificationSettings {
        on = on == null ? List.of("PARTIAL", "FAILED") : on.stream().map(s -> s.toUpperCase(Locale.ROOT)).toList();
        for (String status : on) {
            if (!List.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED").contains(status)) {
                throw new IllegalArgumentException("notification.on: '" + status
                        + "' is not one of SUCCEEDED, PARTIAL, FAILED, CANCELLED");
            }
        }
        if (to == null || to.isEmpty()) {
            throw new IllegalArgumentException("notification.to needs at least one address");
        }
        for (String address : to) {
            if (address == null || !EMAIL.matcher(address).matches()) {
                throw new IllegalArgumentException("notification.to: '" + address + "' is not an email address");
            }
        }
        to = List.copyOf(to);
    }

    public boolean notifiesOn(RunStatus status) {
        return on.contains(status.name());
    }
}
