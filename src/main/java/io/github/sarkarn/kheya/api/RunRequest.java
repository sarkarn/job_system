package io.github.sarkarn.kheya.api;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;

/**
 * Optional body of {@code POST /api/v1/jobs/{code}/runs}:
 * <pre>{ "overrides": { "dryRun": true, "watermark": "2026-01-01T00:00:00Z" }, "parameters": { "region": "EU" } }</pre>
 */
public record RunRequest(Overrides overrides, java.util.Map<String, Object> parameters) {

    @JsonAnySetter
    void unknown(String name, Object value) {
        throw new InvalidRunRequestException("Unknown field '" + name + "'; only overrides and parameters are accepted");
    }

    public record Overrides(Boolean dryRun, String watermark) {

        @JsonAnySetter
        void unknown(String name, Object value) {
            throw new InvalidRunRequestException("Unknown override '" + name + "'; only dryRun and watermark are accepted");
        }
    }

    static RunOptions options(RunRequest request) {
        if (request == null) {
            return RunOptions.NONE;
        }
        if (request.overrides() == null) {
            return RunOptions.parameters(request.parameters());
        }
        Overrides overrides = request.overrides();
        String watermark = overrides.watermark() == null || overrides.watermark().isBlank() ? null : overrides.watermark();
        return new RunOptions(Boolean.TRUE.equals(overrides.dryRun()), watermark, null, null, request.parameters());
    }
}
