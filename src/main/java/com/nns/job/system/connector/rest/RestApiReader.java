package com.nns.job.system.connector.rest;

import com.nns.job.system.connector.Page;
import com.nns.job.system.connector.SourceReader;
import com.nns.job.system.core.error.NonRetryableException;
import com.nns.job.system.core.error.RetryableException;
import com.nns.job.system.definition.ConfigMapper;
import com.nns.job.system.util.MapPaths;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Reads one run's pages from a REST API.
 *
 * <p>Errors: network failures, timeouts, HTTP 408, 429 and 5xx are retryable (with the response's
 * Retry-After, if any); other 4xx, a body that is not JSON, or records not where recordsPath says
 * are not. A 401 with OAuth drops the cached token, so the retry fetches a new one.
 */
final class RestApiReader implements SourceReader {

    private static final int MAX_ERROR_BODY = 500;

    private final String connectionName;
    private final RestConnectionConfig connection;
    private final RestSourceOptions options;
    private final HttpClient http;

    private String oauthToken;
    private Instant oauthTokenExpires = Instant.MIN;

    RestApiReader(String connectionName, RestConnectionConfig connection, RestSourceOptions options) {
        this.connectionName = connectionName;
        this.connection = connection;
        this.options = options;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(connection.timeoutSeconds()))
                .followRedirects(HttpClient.Redirect.NEVER) // a redirect could carry the credentials elsewhere
                .build();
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
        return new Page(records, nextCursor(body, records, pageNumber, pageSize));
    }

    @Override
    public void close() {
        http.close();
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
                throw new NonRetryableException(describe() + ": records must be JSON objects, found " + item);
            }
            records.add((Map<String, Object>) item);
        }
        return records;
    }

    // ------------------------------------------------------------------ HTTP

    private Object send(URI uri) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(connection.timeoutSeconds()))
                .header("Accept", "application/json");
        connection.headers().forEach(request::setHeader);
        options.headers().forEach(request::setHeader);
        authenticate(request);
        if (options.method().equals("POST")) {
            String json = options.body() == null ? "{}" : ConfigMapper.mapper().writeValueAsString(options.body());
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
        } else {
            request.GET();
        }

        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException ex) {
            throw new RetryableException(describe() + ": " + uri.getPath() + " failed: " + ex, ex);
        }

        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            try {
                return ConfigMapper.mapper().readValue(response.body(), Object.class);
            } catch (JacksonException ex) {
                throw new NonRetryableException(describe() + ": response is not JSON: " + ex.getOriginalMessage(), ex);
            }
        }
        String message = describe() + ": HTTP " + status + " from " + uri.getPath() + ": " + shorten(response.body());
        if (status == 401 && "oauth2_client_credentials".equals(connection.auth().type())) {
            oauthToken = null; // the token may have been revoked; get a new one on the retry
            throw new RetryableException(message);
        }
        if (status == 408 || status == 429 || status >= 500) {
            throw new RetryableException(message, null, retryAfter(response));
        }
        throw new NonRetryableException(message);
    }

    private void authenticate(HttpRequest.Builder request) throws IOException, InterruptedException {
        RestConnectionConfig.Auth auth = connection.auth();
        switch (auth.type()) {
            case "api_key" -> request.setHeader(auth.header(), auth.value());
            case "bearer" -> request.setHeader("Authorization", "Bearer " + auth.token());
            case "basic" -> request.setHeader("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString((auth.username() + ":" + auth.password()).getBytes(StandardCharsets.UTF_8)));
            case "oauth2_client_credentials" -> request.setHeader("Authorization", "Bearer " + oauthToken());
            default -> {
            }
        }
    }

    private String oauthToken() throws IOException, InterruptedException {
        if (oauthToken != null && Instant.now().isBefore(oauthTokenExpires)) {
            return oauthToken;
        }
        RestConnectionConfig.Auth auth = connection.auth();
        StringJoiner form = new StringJoiner("&");
        form.add("grant_type=client_credentials");
        form.add("client_id=" + encode(auth.clientId()));
        form.add("client_secret=" + encode(auth.clientSecret()));
        if (auth.scope() != null) {
            form.add("scope=" + encode(auth.scope()));
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(auth.tokenUrl()))
                .timeout(Duration.ofSeconds(connection.timeoutSeconds()))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form.toString()))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException ex) {
            throw new RetryableException(describe() + ": token request failed: " + ex, ex);
        }
        int status = response.statusCode();
        if (status == 429 || status >= 500) {
            throw new RetryableException(describe() + ": token request returned HTTP " + status, null, retryAfter(response));
        }
        if (status < 200 || status >= 300) {
            // Don't echo the body: some servers repeat the submitted credentials.
            throw new NonRetryableException(describe() + ": token request returned HTTP " + status);
        }
        Object token;
        Object expiresIn;
        try {
            Object body = ConfigMapper.mapper().readValue(response.body(), Object.class);
            token = MapPaths.get(body, "access_token");
            expiresIn = MapPaths.get(body, "expires_in");
        } catch (JacksonException ex) {
            throw new NonRetryableException(describe() + ": token response is not JSON", ex);
        }
        if (!(token instanceof String value) || value.isBlank()) {
            throw new NonRetryableException(describe() + ": token response has no access_token");
        }
        long seconds = expiresIn instanceof Number n ? n.longValue() : 300;
        oauthToken = value;
        oauthTokenExpires = Instant.now().plusSeconds(Math.max(0, seconds - 30)); // renew a little early
        return oauthToken;
    }

    // ------------------------------------------------------------------ helpers

    private URI uri(String path, Map<String, Object> params) {
        StringJoiner query = new StringJoiner("&");
        params.forEach((key, value) -> {
            if (value instanceof List<?> list) {
                list.forEach(item -> query.add(encode(key) + "=" + encode(String.valueOf(item))));
            } else if (value != null) {
                query.add(encode(key) + "=" + encode(String.valueOf(value)));
            }
        });
        String base = connection.baseUrl() + (path.startsWith("/") ? path : "/" + path);
        return URI.create(query.length() == 0 ? base : base + (base.contains("?") ? "&" : "?") + query);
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

    /** Retry-After as seconds or an HTTP date; null if absent or unreadable. */
    static Duration retryAfter(HttpResponse<?> response) {
        String value = response.headers().firstValue("Retry-After").orElse(null);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(value.strip())));
        } catch (NumberFormatException ignored) {
            // not seconds; try a date
        }
        try {
            Duration wait = Duration.between(Instant.now(),
                    ZonedDateTime.parse(value.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
            return wait.isNegative() ? Duration.ZERO : wait;
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private String describe() {
        return "Connection '" + connectionName + "'";
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String shorten(String body) {
        if (body == null) {
            return "";
        }
        String flat = body.replaceAll("\\s+", " ").strip();
        return flat.length() > MAX_ERROR_BODY ? flat.substring(0, MAX_ERROR_BODY) + "..." : flat;
    }
}
