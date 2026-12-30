package io.github.sarkarn.kheya.connector.rest;

import java.net.URI;
import java.util.Map;
import java.util.Set;

/**
 * The {@code config} of a {@code rest_api} connection.
 *
 * <pre>
 * baseUrl: https://api.example.com
 * timeoutSeconds: 30
 * headers: {Accept: application/json}
 * auth:                                   # optional
 *   type: api_key                         # none | api_key | bearer | basic | oauth2_client_credentials
 *   header: x-api-key                     # api_key: header name (default X-API-Key)
 *   value: {secret: customers-api-key}    # api_key
 *   token: ...                            # bearer
 *   username: ... / password: ...         # basic
 *   tokenUrl/clientId/clientSecret/scope  # oauth2_client_credentials
 * </pre>
 */
record RestConnectionConfig(String baseUrl, Integer timeoutSeconds, Map<String, String> headers, Auth auth) {

    RestConnectionConfig {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl is required");
        }
        URI uri = URI.create(baseUrl);
        if (!Set.of("http", "https").contains(String.valueOf(uri.getScheme()).toLowerCase())) {
            throw new IllegalArgumentException("baseUrl must be an http or https URL");
        }
        baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        timeoutSeconds = timeoutSeconds == null ? 30 : timeoutSeconds;
        if (timeoutSeconds < 1) {
            throw new IllegalArgumentException("timeoutSeconds must be at least 1");
        }
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        auth = auth == null ? new Auth(null, null, null, null, null, null, null, null, null, null) : auth;
    }

    record Auth(String type, String header, String value, String token, String username, String password,
                String tokenUrl, String clientId, String clientSecret, String scope) {

        Auth {
            type = type == null ? "none" : type;
            switch (type) {
                case "none" -> {
                }
                case "api_key" -> {
                    require(value, "auth.value");
                    header = header == null ? "X-API-Key" : header;
                }
                case "bearer" -> require(token, "auth.token");
                case "basic" -> {
                    require(username, "auth.username");
                    require(password, "auth.password");
                }
                case "oauth2_client_credentials" -> {
                    require(tokenUrl, "auth.tokenUrl");
                    require(clientId, "auth.clientId");
                    require(clientSecret, "auth.clientSecret");
                }
                default -> throw new IllegalArgumentException("auth.type must be one of none, api_key, bearer, basic,"
                        + " oauth2_client_credentials; was '" + type + "'");
            }
        }

        private static void require(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(name + " is required");
            }
        }
    }
}
