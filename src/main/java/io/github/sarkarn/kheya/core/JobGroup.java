package io.github.sarkarn.kheya.core;

import java.util.regex.Pattern;

/**
 * A group of jobs, from groups.json (Cronicle's "categories"). A job joins one with
 * {@code "group": "finance"}.
 *
 * @param enabled       false switches off every job of the group
 * @param maxConcurrent how many of the group's jobs may run at once, across all nodes; null for no limit.
 *                      A start over the limit follows its job's {@code onOverlap}: refused, or queued
 * @param notification  for the group's jobs that have no notification of their own
 */
public record JobGroup(String name, String description, boolean enabled, Integer maxConcurrent,
                       NotificationSettings notification) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,100}");

    public JobGroup {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("a group name must be 1 to 100 letters, digits, '_' or '-'");
        }
        if (maxConcurrent != null && maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be at least 1, was " + maxConcurrent);
        }
    }

    /** The group's limit, or 0 for none. */
    public int cap() {
        return maxConcurrent == null ? 0 : maxConcurrent;
    }
}
