package com.nns.job.system.connector.rest;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A job's {@code destination} options for a {@code rest_api} connection.
 *
 * <pre>
 * destination:
 *   connectionRef: crm_api
 *   path: /customers/{{id}}     # {{field}} takes the row's value (record mode only), URL-encoded
 *   method: PUT                 # POST (default) | PUT | PATCH
 *   mode: record                # record (default): one request per row | batch: one JSON array per batch
 *   wrapIn: items               # batch mode: send {"items": [...]} instead of a bare array
 *   headers: {X-Source: job-system}
 * </pre>
 *
 * A failed request is retried as a whole batch, so use idempotent requests (PUT), or
 * {@code performance.loadBatchSize: 1} with record mode so that only the failed row is sent again.
 */
record RestDestinationOptions(String path, String method, String mode, String wrapIn, Map<String, String> headers) {

    static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.]+)\\s*}}");

    RestDestinationOptions {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        method = method == null ? "POST" : method.toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("POST", "PUT", "PATCH").contains(method)) {
            throw new IllegalArgumentException("method must be POST, PUT or PATCH; was '" + method + "'");
        }
        mode = mode == null ? "record" : mode;
        if (!Set.of("record", "batch").contains(mode)) {
            throw new IllegalArgumentException("mode must be record or batch; was '" + mode + "'");
        }
        if (mode.equals("batch") && PLACEHOLDER.matcher(path).find()) {
            throw new IllegalArgumentException("path: {{field}} placeholders need mode: record");
        }
        if (wrapIn != null && mode.equals("record")) {
            throw new IllegalArgumentException("wrapIn needs mode: batch");
        }
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    boolean batch() {
        return mode.equals("batch");
    }
}
