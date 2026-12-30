package io.github.sarkarn.kheya.pipeline;

import com.jayway.jsonpath.JsonPath;
import io.github.sarkarn.kheya.ApiRuns;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/** Phase 5: a CSV file loaded into a REST API, through the whole pipeline; a refused row is replayed. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FileToRestEndToEndTest {

    static final Path DEFINITIONS;
    static final Path DROPS;
    static final HttpServer API;
    /** Customer id to the JSON the API received for it. */
    static final Map<String, String> STORED = new ConcurrentHashMap<>();
    static final List<String> PATHS = new CopyOnWriteArrayList<>();
    static volatile boolean refuseBadEmails = true;

    static {
        try {
            API = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            API.createContext("/customers/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String id = exchange.getRequestURI().getPath().substring("/customers/".length());
                PATHS.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
                int status = refuseBadEmails && !body.contains("@") ? 422 : 204;
                if (status == 204) {
                    STORED.put(id, body);
                }
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
            });
            API.start();

            DROPS = Files.createTempDirectory("drops");
            Files.writeString(DROPS.resolve("customers_20260301.csv"),
                    "customer_id,email,signup\n1,ann@example.com,2026-03-01\n2,not-an-email,2026-03-02\n3,cy@example.com,2026-03-03\n");

            DEFINITIONS = Files.createTempDirectory("defs5");
            Files.createDirectories(DEFINITIONS.resolve("jobs"));
            Files.writeString(DEFINITIONS.resolve("connections.json"), """
                    {
                      "drops": {"type": "file", "config": {"directory": "%s"}},
                      "crm_api": {
                        "type": "rest_api",
                        "config": {"baseUrl": "http://127.0.0.1:%d", "auth": {"type": "bearer", "token": {"secret": "crm-token"}}}
                      }
                    }
                    """.formatted(DROPS.toString().replace("\\", "/"), API.getAddress().getPort()));
            Files.writeString(DEFINITIONS.resolve("job_types.json"),
                    "{\"FILE_TO_REST\": {\"source\": \"file\", \"destination\": \"rest_api\"}}\n");
            Files.writeString(DEFINITIONS.resolve("templates.json"), "{}\n");
            Files.writeString(DEFINITIONS.resolve("jobs/customers.json"), """
                    {
                      "jobName": "e5_file_to_rest",
                      "source": {"connectionRef": "drops", "path": "customers_*.csv"},
                      "destination": {"connectionRef": "crm_api", "path": "/customers/{{id}}", "method": "PUT"},
                      "transform": {
                        "mapping": {"id": "customer_id", "email": "email", "signup": {"path": "signup", "transform": "timestamp"}},
                        "recordKeyPath": "customer_id"
                      },
                      "tracking": {"writeLogScope": "none", "logPayloads": true}
                    }
                    """);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("kheya.definitions.location", () -> DEFINITIONS.toUri().toString());
        registry.add("secret.crm-token", () -> "t0ken");
    }

    @AfterAll
    static void stopApi() {
        API.stop(0);
    }

    @Autowired
    MockMvc mockMvc;

    @Test
    void aCsvDrop_isLoadedIntoTheApi_andTheRefusedRowIsReplayedOnceTheApiAcceptsIt() throws Exception {
        ResultActions run = ApiRuns.finished(mockMvc, post("/api/v1/jobs/{code}/runs", "e5_file_to_rest"))
                .andExpect(jsonPath("$.status").value("PARTIAL"))
                .andExpect(jsonPath("$.recordsRead").value(3))
                .andExpect(jsonPath("$.recordsLoaded").value(2))
                .andExpect(jsonPath("$.recordsFailed").value(1));
        long runId = ((Number) JsonPath.read(run.andReturn().getResponse().getContentAsString(), "$.runId")).longValue();

        assertThat(STORED).containsOnlyKeys("1", "3");
        assertThat(STORED.get("1")).isEqualTo("{\"id\":\"1\",\"email\":\"ann@example.com\",\"signup\":\"2026-03-01T00:00:00Z\"}");
        mockMvc.perform(get("/api/v1/runs/{id}/failures", runId))
                .andExpect(jsonPath("$.failures[0].recordKey").value("2"))
                .andExpect(jsonPath("$.failures[0].stage").value("LOAD"))
                .andExpect(jsonPath("$.failures[0].errorMessage").value("HTTP 422 from PUT /customers/{{id}}"));

        refuseBadEmails = false;
        ApiRuns.finished(mockMvc, post("/api/v1/runs/{id}/replay", runId))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.recordsLoaded").value(1));
        assertThat(STORED).containsOnlyKeys("1", "2", "3");
        assertThat(PATHS).containsExactly("PUT /customers/1", "PUT /customers/2", "PUT /customers/3", "PUT /customers/2");
    }
}
