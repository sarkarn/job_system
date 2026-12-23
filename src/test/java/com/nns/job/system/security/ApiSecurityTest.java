package com.nns.job.system.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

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
        HttpResponse<String> response = send("GET", "/api/jobs", null);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(response.body()).contains("A valid X-API-Key header is required");
        assertThat(send("POST", "/api/jobs/TestJob/runs", null).statusCode()).isEqualTo(401);
    }

    @Test
    void aWrongKey_isRefused() throws Exception {
        assertThat(send("GET", "/api/jobs", "test-api-kez").statusCode()).isEqualTo(401);
        assertThat(send("GET", "/api/jobs", "").statusCode()).isEqualTo(401);
    }

    @Test
    void theRightKey_isAccepted() throws Exception {
        assertThat(send("GET", "/api/jobs", "test-api-key").statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/jobs/NoSuchJob", "test-api-key").statusCode()).isEqualTo(404);
        assertThat(send("GET", "/actuator/metrics", "test-api-key").statusCode()).isEqualTo(200);
    }

    @Test
    void health_isOpen_butOtherActuatorEndpointsAreNot() throws Exception {
        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/actuator/metrics", null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/nothing-here", null).statusCode()).isEqualTo(401);
    }
}
