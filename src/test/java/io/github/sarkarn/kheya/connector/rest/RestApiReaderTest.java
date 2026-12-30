package io.github.sarkarn.kheya.connector.rest;

import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RestApiReaderTest {

    private record Response(int status, String body, Map<String, String> headers) {
        static Response json(String body) {
            return new Response(200, body, Map.of());
        }
    }

    private HttpServer server;
    private String baseUrl;
    private final List<HttpExchange> requests = Collections.synchronizedList(new ArrayList<>());
    private final RestApiSourceConnector connector = new RestApiSourceConnector();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void route(String path, Function<HttpExchange, Response> handler) {
        server.createContext(path, exchange -> {
            requests.add(exchange);
            Response response = handler.apply(exchange);
            byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
            response.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            exchange.sendResponseHeaders(response.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
    }

    private SourceReader reader(Map<String, Object> options, Map<String, Object> auth) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("baseUrl", baseUrl);
        config.put("timeoutSeconds", 5);
        if (auth != null) {
            config.put("auth", auth);
        }
        return connector.open("test_api", config, connector.parseOptions(options), null);
    }

    private static String query(HttpExchange exchange) {
        return exchange.getRequestURI().getRawQuery();
    }

    @Test
    void pageNumberPaging_followsTotalPages_andSendsParamsAndApiKey() throws Exception {
        route("/customers", exchange -> {
            String q = query(exchange);
            int page = Integer.parseInt(q.replaceAll(".*page=(\\d+).*", "$1"));
            return Response.json("{\"data\":[{\"id\":" + page + "}],\"total_pages\":2}");
        });
        Map<String, Object> options = Map.of("path", "/customers", "recordsPath", "data",
                "params", Map.of("sort", "updated_at"),
                "pagination", Map.of("type", "page_number", "sizeParam", "page_size", "totalPagesPath", "total_pages"));

        try (SourceReader reader = reader(options, Map.of("type", "api_key", "header", "x-api-key", "value", "s3cret"))) {
            Page first = reader.read(null, 50);
            Page second = reader.read(first.nextCursor(), 50);

            assertThat(first.records()).containsExactly(Map.of("id", 1));
            assertThat(first.nextCursor()).isEqualTo(2);
            assertThat(second.records()).containsExactly(Map.of("id", 2));
            assertThat(second.nextCursor()).isNull();
        }
        assertThat(query(requests.get(0))).isEqualTo("sort=updated_at&page=1&page_size=50");
        assertThat(requests.get(0).getRequestHeaders().getFirst("x-api-key")).isEqualTo("s3cret");
    }

    @Test
    void pageNumberPaging_withoutTotal_stopsAtAnEmptyPage() throws Exception {
        route("/items", exchange -> query(exchange).contains("page=3")
                ? Response.json("[]")
                : Response.json("[{\"id\":1}]"));
        Map<String, Object> options = Map.of("path", "/items", "pagination", Map.of("type", "page_number"));

        try (SourceReader reader = reader(options, null)) {
            Object cursor = null;
            int pages = 0;
            do {
                cursor = reader.read(cursor, 10).nextCursor();
                pages++;
            } while (cursor != null);
            assertThat(pages).isEqualTo(3);
        }
    }

    @Test
    void nextLinkPaging_followsRelativeLinks_onTheSameHost() throws Exception {
        route("/orders", exchange -> query(exchange) != null && query(exchange).contains("after=7")
                ? Response.json("{\"items\":[{\"id\":8}],\"next\":null}")
                : Response.json("{\"items\":[{\"id\":7}],\"next\":\"/orders?after=7\"}"));
        Map<String, Object> options = Map.of("path", "/orders", "recordsPath", "items",
                "pagination", Map.of("type", "next_link", "nextLinkPath", "next"));

        try (SourceReader reader = reader(options, null)) {
            Page first = reader.read(null, 10);
            Page second = reader.read(first.nextCursor(), 10);
            assertThat(first.nextCursor()).isEqualTo("/orders?after=7");
            assertThat(second.records()).containsExactly(Map.of("id", 8));
            assertThat(second.nextCursor()).isNull();
        }
    }

    @Test
    void nextLinkToAnotherHost_isRefused_soCredentialsDontLeak() throws Exception {
        Map<String, Object> options = Map.of("path", "/orders",
                "pagination", Map.of("type", "next_link", "nextLinkPath", "next"));

        try (SourceReader reader = reader(options, Map.of("type", "bearer", "token", "t"))) {
            assertThatThrownBy(() -> reader.read("https://evil.example.com/steal", 10))
                    .isInstanceOf(NonRetryableException.class)
                    .hasMessageContaining("refusing to follow");
        }
        assertThat(requests).isEmpty();
    }

    @Test
    void http429_isRetryable_withRetryAfter() {
        route("/x", exchange -> new Response(429, "slow down", Map.of("Retry-After", "7")));

        assertThatThrownBy(() -> reader(Map.of("path", "/x"), null).read(null, 10))
                .isInstanceOfSatisfying(RetryableException.class,
                        ex -> assertThat(ex.getRetryAfter()).isEqualTo(Duration.ofSeconds(7)))
                .hasMessageContaining("HTTP 429");
    }

    @Test
    void http503_isRetryable_andHttp404_isNot() {
        route("/down", exchange -> new Response(503, "maintenance", Map.of()));
        route("/missing", exchange -> new Response(404, "{\"error\":\"no such path\"}", Map.of()));

        assertThatThrownBy(() -> reader(Map.of("path", "/down"), null).read(null, 10))
                .isInstanceOf(RetryableException.class);
        assertThatThrownBy(() -> reader(Map.of("path", "/missing"), null).read(null, 10))
                .isInstanceOf(NonRetryableException.class)
                .hasMessageContaining("HTTP 404").hasMessageContaining("no such path");
    }

    @Test
    void connectionRefused_isRetryable() {
        server.stop(0);

        assertThatThrownBy(() -> reader(Map.of("path", "/x"), null).read(null, 10))
                .isInstanceOf(RetryableException.class);
    }

    @Test
    void unexpectedBodies_areNotRetryable() {
        route("/html", exchange -> Response.json("<html>oops</html>"));
        route("/object", exchange -> Response.json("{\"rows\":[]}"));

        assertThatThrownBy(() -> reader(Map.of("path", "/html"), null).read(null, 10))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("not JSON");
        assertThatThrownBy(() -> reader(Map.of("path", "/object", "recordsPath", "data"), null).read(null, 10))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("recordsPath 'data'");
    }

    @Test
    void oauthClientCredentials_fetchesATokenOnce_andUsesIt() throws Exception {
        route("/token", exchange -> Response.json("{\"access_token\":\"tok-1\",\"expires_in\":3600}"));
        route("/data", exchange -> Response.json("[{\"id\":1}]"));
        Map<String, Object> auth = Map.of("type", "oauth2_client_credentials", "tokenUrl", baseUrl + "/token",
                "clientId", "app", "clientSecret", "pw", "scope", "read");

        try (SourceReader reader = reader(Map.of("path", "/data"), auth)) {
            reader.read(null, 10);
            reader.read(null, 10);
        }

        List<String> paths = requests.stream().map(r -> r.getRequestURI().getPath()).toList();
        assertThat(paths).containsExactly("/token", "/data", "/data");
        assertThat(requests.get(1).getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer tok-1");
    }

    @Test
    void watermark_isFilledIntoParamsHeadersAndBody() throws Exception {
        List<String> bodies = new ArrayList<>();
        route("/changes", exchange -> {
            try {
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
            return Response.json("[]");
        });
        Map<String, Object> options = Map.of("path", "/changes", "method", "POST",
                "params", Map.of("since", "{{watermark}}"),
                "headers", Map.of("X-Since", "{{watermark}}"),
                "body", Map.of("filter", Map.of("updatedAfter", "{{watermark}}"), "tags", List.of("a", "{{watermark}}")));
        Map<String, Object> config = Map.of("baseUrl", baseUrl);

        try (SourceReader reader = connector.open("test_api", config, connector.parseOptions(options),
                new io.github.sarkarn.kheya.connector.Watermark("updated_at", io.github.sarkarn.kheya.connector.WatermarkType.TIMESTAMP,
                        "2026-01-02T03:04:05+01:00"))) {
            reader.read(null, 10);
        }

        assertThat(query(requests.getFirst())).isEqualTo("since=2026-01-02T03%3A04%3A05%2B01%3A00");
        assertThat(requests.getFirst().getRequestHeaders().getFirst("X-Since")).isEqualTo("2026-01-02T03:04:05+01:00");
        assertThat(bodies.getFirst())
                .contains("\"filter\":{\"updatedAfter\":\"2026-01-02T03:04:05+01:00\"}")
                .contains("\"tags\":[\"a\",\"2026-01-02T03:04:05+01:00\"]");
    }

    @Test
    void invalidOptions_failWhenParsed() {
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "/x", "pagination", Map.of("type", "next_link"))))
                .hasMessageContaining("nextLinkPath is required");
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "/x", "verb", "GET")))
                .hasMessageContaining("verb");
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "/x", "body", Map.of())))
                .hasMessageContaining("only allowed with method POST");
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "/x/{{watermark}}")))
                .hasMessageContaining("path cannot contain {{watermark}}");
    }
}
