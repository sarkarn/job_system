package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.definition.ConfigMapper;

/**
 * A pipeline run's progress after a page, saved as JSON on its task instance. A resumed run
 * starts from it: it reads from {@code cursor}, with the same starting watermark, and carries on
 * counting from these totals.
 *
 * @param cursor         the next page's cursor; a JSON value (number, text...)
 * @param startWatermark the watermark the run started from, so the resumed run reads the same records
 * @param maxWatermark   the highest watermark among records handled so far
 */
record Checkpoint(Object cursor, int pages, long read, long loaded, long failed, long skipped,
                  String startWatermark, String maxWatermark) {

    String toJson() {
        return ConfigMapper.mapper().writeValueAsString(this);
    }

    static Checkpoint fromJson(String json) {
        return ConfigMapper.mapper().readValue(json, Checkpoint.class);
    }
}
