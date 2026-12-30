package io.github.sarkarn.kheya.definition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An HTTP call job: one request to a {@code rest_api} connection instead of a pipeline.
 *
 * <pre>
 * "call": {
 *   "connection": "billing_api",
 *   "method": "POST",                          GET (default), POST, PUT, PATCH or DELETE
 *   "path": "/days/{{param.asOf}}/close",      under the connection's baseUrl; parameters are encoded
 *   "params": {"mode": "full"},                optional query parameters
 *   "headers": {"X-Request-Source": "kheya"},  optional, over the connection's headers
 *   "body": {"asOf": "{{param.asOf}}"},        optional JSON body
 *   "expectStatus": [200, 202]                 default: any 2xx
 * }
 * </pre>
 *
 * {@code {{param.x}}} may be used in path, params, headers and body. A status not expected fails
 * the run, naming the status, the method and the path as written here; the response body is never
 * quoted. Network errors, 408, 429 and 5xx are retried as the job's {@code performance} says.
 */
public record CallDefinition(String connection, String method, String path, Map<String, Object> params,
                             Map<String, Object> headers, Object body, List<Integer> expectStatus) {

    static final List<String> METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE");

    public CallDefinition {
        if (connection == null || connection.isBlank()) {
            throw new IllegalArgumentException("call.connection is required");
        }
        method = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method)) {
            throw new IllegalArgumentException("call.method '" + method + "' is not one of " + String.join(", ", METHODS));
        }
        path = path == null || path.isBlank() ? "/" : path;
        params = params == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(params));
        headers = headers == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        headers.forEach((name, value) -> {
            if (!(value instanceof String)) {
                throw new IllegalArgumentException("call.headers." + name + " must be a string");
            }
        });
        expectStatus = expectStatus == null ? List.of() : List.copyOf(expectStatus);
        for (Integer status : expectStatus) {
            if (status == null || status < 100 || status > 599) {
                throw new IllegalArgumentException("call.expectStatus holds " + status + ", which is not an HTTP status");
            }
        }
    }

    /** Whether the answer has a status this call expects. */
    public boolean expects(int status) {
        return expectStatus.isEmpty() ? status >= 200 && status < 300 : expectStatus.contains(status);
    }

    /** The parts that may hold {@code {{param.x}}}, keyed as {@link ParamTemplates} expects for rest_api. */
    public Map<String, Object> templated() {
        Map<String, Object> parts = new LinkedHashMap<>();
        parts.put("path", path);
        parts.put("params", params);
        parts.put("headers", headers);
        if (body != null) {
            parts.put("body", body);
        }
        return parts;
    }
}
