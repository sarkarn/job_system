package io.github.sarkarn.kheya.connector.rest;

import io.github.sarkarn.kheya.connector.DestinationWriter;
import io.github.sarkarn.kheya.connector.LoadResult;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import io.github.sarkarn.kheya.util.MapPaths;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

/**
 * Writes rows to a REST API as JSON. 2xx means written. A 4xx about the data (400, 404, 409,
 * 422, ...) fails the row, or in batch mode every row of the batch; 401 and 403 fail the run,
 * since every row would fail; 408, 429, 5xx and network errors are retried.
 *
 * <p>Messages name the status, method and path template only: a response body or a resolved path
 * may repeat the row's data.
 */
final class RestApiWriter implements DestinationWriter {

    private final RestDestinationOptions options;
    private final RestClient client;

    /**
     * Record mode: how far the last call got before a retryable error. The task retries a batch
     * with the same list, so the retry carries on at the row that failed instead of sending the
     * rows before it again (a POST would create them twice).
     */
    private List<Map<String, Object>> pendingRows;
    private int pendingFrom;
    private long pendingLoaded;
    private Map<Integer, String> pendingFailures;

    RestApiWriter(String connectionName, RestConnectionConfig connection, RestDestinationOptions options) {
        this.options = options;
        this.client = new RestClient(connectionName, connection);
    }

    @Override
    public LoadResult write(List<Map<String, Object>> rows) throws Exception {
        return options.batch() ? writeBatch(rows) : writeRecords(rows);
    }

    private LoadResult writeBatch(List<Map<String, Object>> rows) throws Exception {
        Object body = options.wrapIn() == null ? rows : Map.of(options.wrapIn(), rows);
        String failure = send(client.uri(options.path(), Map.of()), body);
        if (failure == null) {
            return new LoadResult(rows.size());
        }
        Map<Integer, String> failures = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            failures.put(i, failure + " (the whole batch was refused)");
        }
        return new LoadResult(0, failures);
    }

    private LoadResult writeRecords(List<Map<String, Object>> rows) throws Exception {
        boolean retry = rows == pendingRows;
        Map<Integer, String> failures = retry ? pendingFailures : new HashMap<>();
        long loaded = retry ? pendingLoaded : 0;
        int i = retry ? pendingFrom : 0;
        pendingRows = null;
        try {
            for (; i < rows.size(); i++) {
                Map<String, Object> row = rows.get(i);
                String path = resolvePath(row);
                if (path == null) {
                    failures.put(i, "a field in path " + options.path() + " has no value");
                    continue;
                }
                String failure = send(client.uri(path, Map.of()), row);
                if (failure == null) {
                    loaded++;
                } else {
                    failures.put(i, failure);
                }
            }
        } catch (Exception ex) {
            pendingRows = rows;
            pendingFrom = i;
            pendingLoaded = loaded;
            pendingFailures = failures;
            throw ex;
        }
        return new LoadResult(loaded, failures);
    }

    /** The path with each {{field}} replaced by the row's value, URL-encoded; null if one is missing. */
    private String resolvePath(Map<String, Object> row) {
        Matcher matcher = RestDestinationOptions.PLACEHOLDER.matcher(options.path());
        StringBuilder path = new StringBuilder();
        while (matcher.find()) {
            Object value = MapPaths.get(row, matcher.group(1));
            if (value == null || String.valueOf(value).isBlank()) {
                return null;
            }
            String encoded = RestClient.encode(String.valueOf(value)).replace("+", "%20");
            matcher.appendReplacement(path, Matcher.quoteReplacement(encoded));
        }
        matcher.appendTail(path);
        return path.toString();
    }

    /** @return null if written, or why the data was refused */
    private String send(URI uri, Object body) throws Exception {
        String what = options.method() + " " + options.path();
        byte[] json = ConfigMapper.mapper().writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = new LinkedHashMap<>(options.headers());
        headers.put("Content-Type", "application/json");
        HttpRequest request = client.request(uri, headers)
                .method(options.method(), HttpRequest.BodyPublishers.ofByteArray(json))
                .build();
        HttpResponse<String> response = client.send(request, what);
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return null;
        }
        String message = "HTTP " + status + " from " + what;
        if (status == 401 && client.retriesUnauthorized()) {
            throw new RetryableException(client.describe() + ": " + message);
        }
        if (RestClient.isRetryable(status)) {
            throw new RetryableException(client.describe() + ": " + message, null, RestClient.retryAfter(response));
        }
        if (status == 401 || status == 403 || status == 405) {
            throw new NonRetryableException(client.describe() + ": " + message
                    + " (credentials or permissions, not data: no row could be written)");
        }
        return message;
    }

    @Override
    public void close() {
        client.close();
    }
}
