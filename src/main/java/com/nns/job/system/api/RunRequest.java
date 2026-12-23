package com.nns.job.system.api;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.nns.job.system.core.RunOptions;
import com.nns.job.system.core.error.InvalidRunRequestException;

/**
 * Optional body of {@code POST /api/jobs/{code}/runs}:
 * <pre>{ "overrides": { "dryRun": true, "watermark": "2026-01-01T00:00:00Z" } }</pre>
 */
public record RunRequest(Overrides overrides) {

    public record Overrides(Boolean dryRun, String watermark) {

        @JsonAnySetter
        void unknown(String name, Object value) {
            throw new InvalidRunRequestException("Unknown override '" + name + "'; only dryRun and watermark are accepted");
        }
    }

    static RunOptions options(RunRequest request) {
        if (request == null || request.overrides() == null) {
            return RunOptions.NONE;
        }
        Overrides overrides = request.overrides();
        String watermark = overrides.watermark() == null || overrides.watermark().isBlank() ? null : overrides.watermark();
        return new RunOptions(Boolean.TRUE.equals(overrides.dryRun()), watermark, null);
    }
}
