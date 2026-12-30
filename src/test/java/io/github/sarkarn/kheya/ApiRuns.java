package io.github.sarkarn.kheya;

import com.jayway.jsonpath.JsonPath;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.ConfigurableMockMvcBuilder;

import java.time.Duration;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Test helpers for the asynchronous run API. */
public final class ApiRuns {

    public static final String API_KEY = "test-api-key";

    private ApiRuns() {
    }

    /**
     * Performs the request; if it answers 202, polls the run at Location until it is no longer
     * RUNNING and returns that GET. Otherwise returns the request's own response.
     */
    public static ResultActions finished(MockMvc mockMvc, MockHttpServletRequestBuilder request) throws Exception {
        ResultActions started = mockMvc.perform(request);
        if (started.andReturn().getResponse().getStatus() != 202) {
            return started;
        }
        String location = started.andReturn().getResponse().getHeader("Location");
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (true) {
            ResultActions current = mockMvc.perform(get(location));
            String status = JsonPath.read(current.andReturn().getResponse().getContentAsString(), "$.status");
            if (!"RUNNING".equals(status)) {
                return current;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Run at " + location + " still RUNNING after 60s");
            }
            Thread.sleep(20);
        }
    }

    /** Sends the test API key with every MockMvc request. */
    @Component
    static class ApiKeyHeader implements MockMvcBuilderCustomizer {

        @Override
        public void customize(ConfigurableMockMvcBuilder<?> builder) {
            builder.defaultRequest(MockMvcRequestBuilders.get("/").header("X-API-Key", API_KEY));
        }
    }
}
