package io.github.sarkarn.kheya.security;

import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The API needs a key; the health check does not. Through a real port, so the whole filter chain runs. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ApiSecurityTest {

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String apiKey) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (apiKey != null) {
            request.header("X-API-Key", apiKey);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void withoutAKey_theApiAnswers401_asAProblem() throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/jobs", null);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(response.body()).contains("A valid X-API-Key header is required");
        assertThat(send("POST", "/api/v1/jobs/HelloJob/runs", null).statusCode()).isEqualTo(401);
    }

    @Test
    void aWrongKey_isRefused() throws Exception {
        assertThat(send("GET", "/api/v1/jobs", "test-api-kez").statusCode()).isEqualTo(401);
        assertThat(send("GET", "/api/v1/jobs", "").statusCode()).isEqualTo(401);
    }

    @Test
    void theRightKey_isAccepted() throws Exception {
        assertThat(send("GET", "/api/v1/jobs", "test-api-key").statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/v1/jobs/NoSuchJob", "test-api-key").statusCode()).isEqualTo(404);
        assertThat(send("GET", "/actuator/metrics", "test-api-key").statusCode()).isEqualTo(200);
    }

    @Test
    void health_isOpen_butOtherActuatorEndpointsAreNot() throws Exception {
        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/actuator/metrics", null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/nothing-here", null).statusCode()).isEqualTo(401);
    }

    @Autowired
    MeterRegistry meters;

    private List<Map<String, Object>> audit(String query) throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/audit" + query, "test-api-key");
        assertThat(response.statusCode()).isEqualTo(200);
        return JsonPath.read(response.body(), "$");
    }

    @Test
    void aReadKey_mayOnlyRead_andItsRefusalsAreAudited() throws Exception {
        assertThat(send("GET", "/api/v1/jobs", "test-read-key").statusCode()).isEqualTo(200);

        HttpResponse<String> refused = send("POST", "/api/v1/jobs/HelloJob/runs", "test-read-key");
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(refused.body()).contains("The key 'reporting' may not POST /api/v1/jobs/HelloJob/runs");
        assertThat(send("GET", "/api/v1/audit", "test-read-key").statusCode()).isEqualTo(403);

        assertThat(audit("?since=2999-01-01T00:00:00Z")).isEmpty();
        assertThat(audit("?jobName=HelloJob")).anySatisfy(entry -> assertThat(entry)
                .containsEntry("actor", "reporting")
                .containsEntry("action", "POST /api/v1/jobs/{jobName}/runs")
                .containsEntry("jobName", "HelloJob")
                .containsEntry("outcome", 403)
                .hasEntrySatisfying("details", details -> assertThat((String) details).contains("its role does not allow it")));
    }

    @Test
    void anOperateKey_startsRuns_asItsName_butMayNotReload() throws Exception {
        HttpResponse<String> started = send("POST", "/api/v1/jobs/HelloJob/runs", "test-operate-key");
        assertThat(started.statusCode()).isEqualTo(202);
        int runId = JsonPath.read(started.body(), "$.runId");

        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        String run;
        do {
            run = send("GET", "/api/v1/runs/" + runId, "test-read-key").body();
        } while ("RUNNING".equals(JsonPath.read(run, "$.status")) && System.nanoTime() < deadline);
        assertThat((String) JsonPath.read(run, "$.startedBy")).isEqualTo("ops-team");

        assertThat(send("POST", "/api/v1/definitions/reload", "test-operate-key").statusCode()).isEqualTo(403);
        assertThat(send("POST", "/api/v1/definitions/reload", "test-api-key").statusCode()).isEqualTo(200);

        List<Map<String, Object>> entries = audit("?limit=20");
        assertThat(entries).anySatisfy(entry -> assertThat(entry)
                .containsEntry("actor", "ops-team").containsEntry("action", "POST /api/v1/jobs/{jobName}/runs")
                .containsEntry("runId", runId).containsEntry("outcome", 202));
        assertThat(entries).anySatisfy(entry -> assertThat(entry)
                .containsEntry("actor", "ops-team").containsEntry("action", "POST /api/v1/definitions/reload")
                .containsEntry("outcome", 403));
        assertThat(entries).anySatisfy(entry -> assertThat(entry)
                .containsEntry("actor", "key-1").containsEntry("action", "POST /api/v1/definitions/reload")
                .containsEntry("outcome", 200));
    }

    @Test
    void requestsWithoutAValidKey_areCounted_notAudited() throws Exception {
        double before = meters.counter("kheya.api.unauthorized").count();
        int entries = audit("?limit=1000").size();

        assertThat(send("POST", "/api/v1/jobs/HelloJob/runs", "not-a-key").statusCode()).isEqualTo(401);

        assertThat(meters.counter("kheya.api.unauthorized").count()).isEqualTo(before + 1);
        assertThat(audit("?limit=1000")).hasSize(entries);
    }
}
