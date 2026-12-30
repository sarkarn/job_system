package io.github.sarkarn.kheya.connector.rest;

import io.github.sarkarn.kheya.connector.DestinationWriter;
import io.github.sarkarn.kheya.connector.LoadResult;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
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

class RestApiWriterTest {

    /** A request the fake API received. */
    record Received(String method, String path, String body, String auth) {
    }

    private HttpServer server;
    private String baseUrl;
    private final List<Received> received = Collections.synchronizedList(new ArrayList<>());
    private Function<Received, Integer> status = request -> 200;
    private final RestApiDestinationConnector connector = new RestApiDestinationConnector();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Received request = new Received(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                    exchange.getRequestHeaders().getFirst("Authorization"));
            received.add(request);
            int code = status.apply(request);
            byte[] body = ("{\"error\":\"echo " + request.body() + "\"}").getBytes(StandardCharsets.UTF_8);
            if (code == 429) {
                exchange.getResponseHeaders().add("Retry-After", "7");
            }
            exchange.sendResponseHeaders(code, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private DestinationWriter writer(Map<String, Object> options) throws Exception {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("baseUrl", baseUrl);
        config.put("timeoutSeconds", 5);
        config.put("auth", Map.of("type", "bearer", "token", "t0k"));
        return connector.open("crm_api", config, connector.parseOptions(options));
    }

    private static Map<String, Object> row(Object id, String email) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("email", email);
        return row;
    }

    @Test
    void recordMode_sendsOneRequestPerRow_toItsOwnPath() throws Exception {
        try (DestinationWriter writer = writer(Map.of("path", "/customers/{{id}}", "method", "put"))) {
            LoadResult result = writer.write(List.of(row(1, "a@x.io"), row("b 2", "b@x.io")));

            assertThat(result.loaded()).isEqualTo(2);
            assertThat(result.failures()).isEmpty();
        }
        assertThat(received).extracting(Received::method, Received::path).containsExactly(
                org.assertj.core.groups.Tuple.tuple("PUT", "/customers/1"),
                org.assertj.core.groups.Tuple.tuple("PUT", "/customers/b%202"));
        assertThat(received.getFirst().body()).isEqualTo("{\"id\":1,\"email\":\"a@x.io\"}");
        assertThat(received.getFirst().auth()).isEqualTo("Bearer t0k");
    }

    @Test
    void aRowTheApiRefuses_failsAlone_andTheMessageRepeatsNoData() throws Exception {
        status = request -> request.body().contains("bad@") ? 422 : 201;
        try (DestinationWriter writer = writer(Map.of("path", "/customers/{{id}}", "method", "PUT"))) {
            LoadResult result = writer.write(List.of(row(1, "a@x.io"), row(2, "bad@x.io"), row(null, "c@x.io")));

            assertThat(result.loaded()).isEqualTo(1);
            assertThat(result.failures()).containsOnlyKeys(1, 2);
            assertThat(result.failures().get(1)).isEqualTo("HTTP 422 from PUT /customers/{{id}}");
            assertThat(result.failures().get(2)).isEqualTo("a field in path /customers/{{id}} has no value");
        }
    }

    @Test
    void batchMode_sendsOneArray_optionallyWrapped_andARefusalFailsTheWholeBatch() throws Exception {
        try (DestinationWriter writer = writer(Map.of("path", "/customers/bulk", "mode", "batch", "wrapIn", "items"))) {
            assertThat(writer.write(List.of(row(1, "a@x.io"), row(2, "b@x.io"))).loaded()).isEqualTo(2);
            assertThat(received.getLast().body())
                    .isEqualTo("{\"items\":[{\"id\":1,\"email\":\"a@x.io\"},{\"id\":2,\"email\":\"b@x.io\"}]}");

            status = request -> 400;
            LoadResult refused = writer.write(List.of(row(1, "a@x.io"), row(2, "b@x.io")));
            assertThat(refused.loaded()).isZero();
            assertThat(refused.failures()).hasSize(2).allSatisfy((index, reason) ->
                    assertThat(reason).isEqualTo("HTTP 400 from POST /customers/bulk (the whole batch was refused)"));
        }
    }

    @Test
    void serverErrorsAndThrottling_areRetryable_withRetryAfter_whileBadCredentialsFailTheRun() throws Exception {
        try (DestinationWriter writer = writer(Map.of("path", "/customers"))) {
            status = request -> 503;
            assertThatThrownBy(() -> writer.write(List.of(row(1, "a@x.io"))))
                    .isInstanceOf(RetryableException.class).hasMessageNotContaining("a@x.io");
            status = request -> 429;
            assertThatThrownBy(() -> writer.write(List.of(row(1, "a@x.io"))))
                    .isInstanceOfSatisfying(RetryableException.class,
                            ex -> assertThat(ex.getRetryAfter()).isEqualTo(Duration.ofSeconds(7)));
            status = request -> 403;
            assertThatThrownBy(() -> writer.write(List.of(row(1, "a@x.io"))))
                    .isInstanceOf(NonRetryableException.class).hasMessageContaining("HTTP 403 from POST /customers");
        }
    }

    @Test
    void badOptions_areRefused() {
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "/c/{{id}}", "mode", "batch")))
                .hasMessageContaining("placeholders need mode: record");
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "/c", "method", "DELETE")))
                .hasMessageContaining("method must be POST, PUT or PATCH");
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "/c", "wrapIn", "items")))
                .hasMessageContaining("wrapIn needs mode: batch");
    }

    @Test
    void aRetriedBatch_carriesOnAtTheRowThatFailed_withoutSendingEarlierRowsAgain() throws Exception {
        int[] calls = {0};
        status = request -> ++calls[0] == 2 ? 503 : request.path().endsWith("/3") ? 422 : 201;
        List<Map<String, Object>> rows = List.of(row(1, "a@x.com"), row(2, "b@x.com"), row(3, "c@x.com"));
        try (DestinationWriter writer = writer(Map.of("path", "/contacts/{{id}}", "method", "PUT"))) {
            assertThatThrownBy(() -> writer.write(rows)).isInstanceOf(RetryableException.class);

            LoadResult retried = writer.write(rows);

            assertThat(retried.loaded()).isEqualTo(2);
            assertThat(retried.failures()).containsOnlyKeys(2);
            assertThat(received).extracting(Received::path)
                    .containsExactly("/contacts/1", "/contacts/2", "/contacts/2", "/contacts/3");

            received.clear();
            assertThat(writer.write(rows).loaded()).as("a new batch starts at its first row").isEqualTo(2);
            assertThat(received).hasSize(3);
        }
    }
}
