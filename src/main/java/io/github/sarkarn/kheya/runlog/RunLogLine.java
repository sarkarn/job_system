package io.github.sarkarn.kheya.runlog;

import java.time.Instant;

/** One line of a run's log. {@code seq} counts from 1 within the run. */
public record RunLogLine(int seq, Instant loggedAt, String level, String logger, String message) {
}
