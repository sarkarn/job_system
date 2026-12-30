package io.github.sarkarn.kheya.pipeline;

import java.util.Map;

/**
 * Per-record Java for a pipeline job, for logic the mapping can't express. Declare it as a bean
 * and name the bean in the job's {@code transform.hook}. It runs after the mapping and before
 * the required-field check.
 */
@FunctionalInterface
public interface RecordHook {

    /**
     * @param row    the mapped row; may be changed in place and returned
     * @param source the original source record (read only)
     * @return the row to load, or {@code null} to skip the record (counted as neither loaded nor
     * failed). Throw RecordRejectedException to count it as failed.
     */
    Map<String, Object> apply(Map<String, Object> row, Map<String, Object> source);
}
