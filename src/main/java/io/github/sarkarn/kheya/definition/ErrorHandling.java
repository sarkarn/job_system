package io.github.sarkarn.kheya.definition;

import java.util.Set;

/**
 * What a run does about records that fail (rejected by the transform, or refused by the destination).
 *
 * <pre>
 * errorHandling:
 *   strategy: continue_on_error        # continue_on_error (default) | fail_fast
 *   maxFailedRecords: 100              # optional: the run fails once more records than this have failed
 *   watermarkPolicy: hold_on_failure   # hold_on_failure (default) | advance_past_failures
 * </pre>
 *
 * {@code hold_on_failure}: if any record failed, the watermark stays where it was, so the next
 * run reads the failed records again. {@code advance_past_failures}: the watermark follows the
 * records that were loaded; failed records are left in the write log.
 */
public record ErrorHandling(String strategy, Integer maxFailedRecords, String watermarkPolicy) {

    public static final String CONTINUE_ON_ERROR = "continue_on_error";
    public static final String FAIL_FAST = "fail_fast";
    public static final String HOLD_ON_FAILURE = "hold_on_failure";
    public static final String ADVANCE_PAST_FAILURES = "advance_past_failures";

    public ErrorHandling {
        strategy = strategy == null ? CONTINUE_ON_ERROR : strategy;
        if (!Set.of(CONTINUE_ON_ERROR, FAIL_FAST).contains(strategy)) {
            throw new IllegalArgumentException("errorHandling.strategy must be continue_on_error or fail_fast; was '"
                    + strategy + "'");
        }
        if (maxFailedRecords != null && maxFailedRecords < 0) {
            throw new IllegalArgumentException("errorHandling.maxFailedRecords must not be negative");
        }
        watermarkPolicy = watermarkPolicy == null ? HOLD_ON_FAILURE : watermarkPolicy;
        if (!Set.of(HOLD_ON_FAILURE, ADVANCE_PAST_FAILURES).contains(watermarkPolicy)) {
            throw new IllegalArgumentException("errorHandling.watermarkPolicy must be hold_on_failure or"
                    + " advance_past_failures; was '" + watermarkPolicy + "'");
        }
    }

    public static ErrorHandling defaults() {
        return new ErrorHandling(null, null, null);
    }

    public boolean failFast() {
        return strategy.equals(FAIL_FAST);
    }

    public boolean holdOnFailure() {
        return watermarkPolicy.equals(HOLD_ON_FAILURE);
    }
}
