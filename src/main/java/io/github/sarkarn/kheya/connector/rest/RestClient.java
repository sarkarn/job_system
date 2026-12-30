package io.github.sarkarn.kheya.connector.rest;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import io.github.sarkarn.kheya.util.MapPaths;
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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * HTTP for one run of a {@code rest_api} connection, reading or writing: the connection's
 * headers and authentication (with a cached OAuth token), timeouts, no redirects, and the
 * classification of failures (network errors, 408, 429 and 5xx are retryable).
 */
final class RestClient implements AutoCloseable {

    private final String connectionName;
    private final RestConnectionConfig connection;
    private final HttpClient http;

    private String oauthToken;
    private Instant oauthTokenExpires = Instant.MIN;

    RestClient(String connectionName, RestConnectionConfig connection) {
        this.connectionName = connectionName;
        this.connection = connection;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(connection.timeoutSeconds()))
                .followRedirects(HttpClient.Redirect.NEVER) // a redirect could carry the credentials elsewhere
                .build();
    }

    RestConnectionConfig connection() {
        return connection;
    }

    /** A request to {@code uri} with the connection's timeout, headers and credentials. */
    HttpRequest.Builder request(URI uri, Map<String, String> extraHeaders) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(connection.timeoutSeconds()))
                .header("Accept", "application/json");
        connection.headers().forEach(request::setHeader);
        extraHeaders.forEach(request::setHeader);
        authenticate(request);
        return request;
    }

    /**
     * Sends the request. A 401 with OAuth drops the cached token, so a retry fetches a new one.
     *
     * @throws RetryableException if the request failed on the way or the answer is 408, 429 or 5xx
     */
    HttpResponse<String> send(HttpRequest request, String what) throws InterruptedException {
        return send(request, what, HttpResponse.BodyHandlers.ofString());
    }

    /** As {@link #send(HttpRequest, String)}, reading the body with {@code body} (discarding it, say). */
    <T> HttpResponse<T> send(HttpRequest request, String what, HttpResponse.BodyHandler<T> body)
            throws InterruptedException {
        HttpResponse<T> response;
        try {
            response = http.send(request, body);
        } catch (IOException ex) {
            throw new RetryableException(describe() + ": " + what + " failed: " + ex, ex);
        }
        int status = response.statusCode();
        if (status == 401 && "oauth2_client_credentials".equals(connection.auth().type())) {
            oauthToken = null;
        }
        return response;
    }

    static boolean isRetryable(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    /** Whether a 401 should be retried: with OAuth the token may have been revoked. */
    boolean retriesUnauthorized() {
        return "oauth2_client_credentials".equals(connection.auth().type());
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

    /** The connection's base URL plus {@code path} and query parameters (lists repeat the parameter). */
    URI uri(String path, Map<String, Object> params) {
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

    String describe() {
        return "Connection '" + connectionName + "'";
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        http.close();
    }
}
