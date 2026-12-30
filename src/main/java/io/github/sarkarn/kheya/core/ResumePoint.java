package io.github.sarkarn.kheya.core;

/**
 * A failed run to carry on from.
 *
 * @param runId      the failed run
 * @param checkpoint the checkpoint its task saved, or {@code null} if it failed before saving one
 */
public record ResumePoint(Long runId, String checkpoint) {
}
