package io.github.sarkarn.kheya.connector.rest;

import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import io.github.sarkarn.kheya.util.MapPaths;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads one run's pages from a REST API.
 *
 * <p>Errors: network failures, timeouts, HTTP 408, 429 and 5xx are retryable (with the response's
 * Retry-After, if any); other 4xx, a body that is not JSON, or records not where recordsPath says
 * are not. A 401 with OAuth drops the cached token, so the retry fetches a new one.
 */
final class RestApiReader implements SourceReader {

    private static final int MAX_ERROR_BODY = 500;

    private final RestConnectionConfig connection;
    private final RestSourceOptions options;
    private final RestClient client;

    RestApiReader(String connectionName, RestConnectionConfig connection, RestSourceOptions options) {
        this.connection = connection;
        this.options = options;
        this.client = new RestClient(connectionName, connection);
    }

    @Override
    public Page read(Object cursor, int pageSize) throws Exception {
        RestSourceOptions.Pagination paging = options.pagination();
        URI uri;
        Integer pageNumber = null;
        switch (paging.type()) {
            case "page_number" -> {
                pageNumber = cursor == null ? paging.startPage() : ((Number) cursor).intValue();
                Map<String, Object> params = new LinkedHashMap<>(options.params());
                params.put(paging.pageParam(), pageNumber);
                if (paging.sizeParam() != null) {
                    params.put(paging.sizeParam(), pageSize);
                }
                uri = uri(options.path(), params);
            }
            case "next_link" -> {
                if (cursor == null) {
                    Map<String, Object> params = new LinkedHashMap<>(options.params());
                    if (paging.sizeParam() != null) {
                        params.put(paging.sizeParam(), pageSize);
                    }
                    uri = uri(options.path(), params);
                } else {
                    uri = sameOrigin(URI.create(connection.baseUrl() + "/").resolve(String.valueOf(cursor)));
                }
            }
            default -> uri = uri(options.path(), options.params());
        }

        Object body = send(uri);
        List<Map<String, Object>> records = records(body);
        Object next = nextCursor(body, records, pageNumber, pageSize);
        if (pageNumber != null && paging.totalPagesPath() != null
                && MapPaths.get(body, paging.totalPagesPath()) instanceof Number total && total.intValue() > 0) {
            int done = pageNumber - paging.startPage() + 1;
            int pages = total.intValue() - paging.startPage() + 1;
            double progress = next == null ? 1.0 : Math.min(1.0, (double) done / Math.max(pages, 1));
            return new Page(records, next, progress, "page " + done + " of " + pages);
        }
        return new Page(records, next);
    }

    @Override
    public void close() {
        client.close();
    }

    // ------------------------------------------------------------------ paging

    private Object nextCursor(Object body, List<Map<String, Object>> records, Integer pageNumber, int pageSize) {
        RestSourceOptions.Pagination paging = options.pagination();
        return switch (paging.type()) {
            case "page_number" -> {
                if (paging.totalPagesPath() != null) {
                    Object total = MapPaths.get(body, paging.totalPagesPath());
                    if (!(total instanceof Number totalPages)) {
                        throw new NonRetryableException(describe() + ": no number at totalPagesPath '"
                                + paging.totalPagesPath() + "'");
                    }
                    yield pageNumber < totalPages.intValue() ? pageNumber + 1 : null;
                }
                boolean lastPage = records.isEmpty() || (paging.sizeParam() != null && records.size() < pageSize);
                yield lastPage ? null : pageNumber + 1;
            }
            case "next_link" -> {
                Object next = MapPaths.get(body, paging.nextLinkPath());
                yield next instanceof String link && !link.isBlank() ? link : null;
            }
            default -> null;
        };
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> records(Object body) {
        Object found = MapPaths.get(body, options.recordsPath());
        if (!(found instanceof List<?> list)) {
            throw new NonRetryableException(describe() + ": no list of records at "
                    + (options.recordsPath() == null ? "the top of the response" : "recordsPath '" + options.recordsPath() + "'"));
        }
        List<Map<String, Object>> records = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map)) {
                throw new NonRetryableException(describe() + ": records must be JSON objects, found "
                        + io.github.sarkarn.kheya.util.Values.describe(item));
            }
            records.add((Map<String, Object>) item);
        }
        return records;
    }

    // ------------------------------------------------------------------ HTTP

    private Object send(URI uri) throws IOException, InterruptedException {
        HttpRequest.Builder request = client.request(uri, options.headers());
        if (options.method().equals("POST")) {
            String json = options.body() == null ? "{}" : ConfigMapper.mapper().writeValueAsString(options.body());
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
        } else {
            request.GET();
        }
        HttpResponse<String> response = client.send(request.build(), uri.getPath());

        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            try {
                return ConfigMapper.mapper().readValue(response.body(), Object.class);
            } catch (JacksonException ex) {
                throw new NonRetryableException(describe() + ": response is not JSON: " + ex.getOriginalMessage(), ex);
            }
        }
        String message = describe() + ": HTTP " + status + " from " + uri.getPath() + ": " + shorten(response.body());
        if (status == 401 && client.retriesUnauthorized()) {
            throw new RetryableException(message); // the token may have been revoked; the retry gets a new one
        }
        if (RestClient.isRetryable(status)) {
            throw new RetryableException(message, null, RestClient.retryAfter(response));
        }
        throw new NonRetryableException(message);
    }

    // ------------------------------------------------------------------ helpers

    private URI uri(String path, Map<String, Object> params) {
        return client.uri(path, params);
    }

    /**
     * Next links must stay on the connection's scheme, host and port: the request carries the
     * connection's credentials, which must not be sent wherever a response points.
     */
    private URI sameOrigin(URI next) {
        URI base = URI.create(connection.baseUrl());
        if (!base.getScheme().equalsIgnoreCase(String.valueOf(next.getScheme()))
                || !base.getHost().equalsIgnoreCase(String.valueOf(next.getHost()))
                || port(base) != port(next)) {
            throw new NonRetryableException(describe() + ": next link " + next.getScheme() + "://" + next.getHost()
                    + " is not on " + base.getScheme() + "://" + base.getHost() + "; refusing to follow it");
        }
        return next;
    }

    private static int port(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    static Duration retryAfter(HttpResponse<?> response) {
        return RestClient.retryAfter(response);
    }

    private String describe() {
        return client.describe();
    }

    private static String shorten(String body) {
        if (body == null) {
            return "";
        }
        String flat = body.replaceAll("\\s+", " ").strip();
        return flat.length() > MAX_ERROR_BODY ? flat.substring(0, MAX_ERROR_BODY) + "..." : flat;
    }
}
