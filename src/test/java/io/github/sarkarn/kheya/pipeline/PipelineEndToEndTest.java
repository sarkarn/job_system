package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.ApiRuns;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Jobs defined only in YAML (src/test/resources/e2e-definitions), run through the API: a mock
 * REST API as the source and a real Postgres as the destination.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class PipelineEndToEndTest {

    @Container
    static final PostgreSQLContainer WAREHOUSE = new PostgreSQLContainer("postgres:17-alpine");

    static HttpServer api;
    static final AtomicInteger customerRequests = new AtomicInteger();
    static final List<String> authHeaders = new ArrayList<>();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        startApi();
        registry.add("kheya.definitions.location", () -> "classpath:e2e-definitions/");
        registry.add("e2e.api.url", () -> "http://127.0.0.1:" + api.getAddress().getPort());
        registry.add("e2e.pg.url", WAREHOUSE::getJdbcUrl);
        registry.add("e2e.pg.user", WAREHOUSE::getUsername);
        registry.add("secret.warehouse-password", WAREHOUSE::getPassword);
        registry.add("secret.shop-api-token", () -> "tok-123");
    }

    @TestConfiguration
    static class Hooks {
        @Bean
        RecordHook tagWithSource() {
            return (row, source) -> {
                Map<String, Object> tagged = new LinkedHashMap<>(row);
                tagged.put("source_system", "shop");
                return tagged;
            };
        }
    }

    @Autowired
    MockMvc mockMvc;

    private static void startApi() throws IOException {
        if (api != null) {
            return;
        }
        api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/customers", exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            if (customerRequests.incrementAndGet() == 1) {
                respond(exchange, 503, "{\"error\":\"warming up\"}");
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            String body = query.contains("page=1&")
                    ? "{\"data\":[{\"id\":\"1\",\"contact\":{\"email\":\" Ann@Example.com \",\"city\":\"Oslo\"}},"
                    + "{\"id\":\"2\",\"contact\":{\"email\":\"bob@example.com\"}}],\"meta\":{\"total_pages\":2}}"
                    : "{\"data\":[{\"id\":\"3\",\"contact\":{\"email\":\"   \"}},"
                    + "{\"id\":\"4\",\"contact\":{\"email\":\"di@example.com\",\"city\":\"Bergen\"}}],\"meta\":{\"total_pages\":2}}";
            respond(exchange, 200, body);
        });
        api.createContext("/products", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String body = query == null
                    ? "{\"items\":[{\"sku\":\"A-1\",\"price\":\"9.50\"}],\"links\":{\"next\":\"/products?cursor=2\"}}"
                    : "{\"items\":[{\"sku\":\"B-2\",\"price\":\"12\"}],\"links\":{\"next\":null}}";
            respond(exchange, 200, body);
        });
        api.start();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @BeforeAll
    static void createTables() throws Exception {
        sql("CREATE SCHEMA IF NOT EXISTS shop",
                "CREATE TABLE IF NOT EXISTS shop.customers (customer_id BIGINT PRIMARY KEY, email TEXT NOT NULL, city TEXT)",
                "CREATE TABLE IF NOT EXISTS shop.products (sku TEXT PRIMARY KEY, price NUMERIC(10,2), source_system TEXT)");
    }

    @AfterAll
    static void stopApi() {
        api.stop(0);
    }

    private static void sql(String... statements) throws Exception {
        try (Connection c = DriverManager.getConnection(WAREHOUSE.getJdbcUrl(), WAREHOUSE.getUsername(), WAREHOUSE.getPassword());
             Statement s = c.createStatement()) {
            for (String statement : statements) {
                s.execute(statement);
            }
        }
    }

    private static List<String> rows(String query) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(WAREHOUSE.getJdbcUrl(), WAREHOUSE.getUsername(), WAREHOUSE.getPassword());
             Statement s = c.createStatement(); ResultSet rs = s.executeQuery(query)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return rows;
    }

    @Test
    void jsonJobs_areLoaded_withTheirJobType() throws Exception {
        mockMvc.perform(get("/api/v1/jobs/{code}", "e2e_customers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobType").value("REST_API_TO_POSTGRES"));
        mockMvc.perform(get("/api/v1/jobs/{code}", "e2e_products")).andExpect(status().isOk());
    }

    @Test
    void customers_retryAThrottledRead_rejectABadRecord_andEndPartial_andRerunsAreIdempotent() throws Exception {
        for (int run = 0; run < 2; run++) {
            ApiRuns.finished(mockMvc, post("/api/v1/jobs/{code}/runs", "e2e_customers"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("PARTIAL"))
                    .andExpect(jsonPath("$.recordsRead").value(4))
                    .andExpect(jsonPath("$.recordsLoaded").value(3))
                    .andExpect(jsonPath("$.recordsFailed").value(1))
                    .andExpect(jsonPath("$.pages").value(2));
        }

        assertThat(rows("SELECT customer_id || ':' || email || ':' || city FROM shop.customers ORDER BY customer_id"))
                .containsExactly("1:ann@example.com:Oslo", "2:bob@example.com:unknown", "4:di@example.com:Bergen");
        assertThat(customerRequests).hasValue(5); // one 503, then two pages per run
        assertThat(authHeaders).containsOnly("Bearer tok-123");
    }

    @Test
    void products_aSecondJobOfTheSameType_needsNoJavaBeyondItsHook() throws Exception {
        ApiRuns.finished(mockMvc, post("/api/v1/jobs/{code}/runs", "e2e_products"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.recordsLoaded").value(2));

        assertThat(rows("SELECT sku || ':' || price || ':' || source_system FROM shop.products ORDER BY sku"))
                .containsExactly("A-1:9.50:shop", "B-2:12.00:shop");
    }

    @Test
    void aDisabledJob_cannotBeRun() throws Exception {
        mockMvc.perform(post("/api/v1/jobs/{code}/runs", "e2e_disabled"))
                .andExpect(status().isConflict());
    }
}
