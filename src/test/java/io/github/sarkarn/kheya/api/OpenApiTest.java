package io.github.sarkarn.kheya.api;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenApiTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @Test
    void theDocument_describesEveryEndpoint_allUnderV1() throws Exception {
        String body = mockMvc.perform(get("/api/v1/openapi").header("X-API-Key", "test-read-key"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        Map<String, Object> paths = JsonPath.read(body, "$.paths");
        Set<String> documented = new TreeSet<>();
        paths.forEach((path, operations) -> ((Map<?, ?>) operations).keySet()
                .forEach(method -> documented.add(method.toString().toUpperCase() + " " + path)));

        Set<String> served = new TreeSet<>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            if (handler.getBeanType().getPackageName().equals(ApiExceptionHandler.class.getPackageName())) {
                info.getPathPatternsCondition().getPatternValues().forEach(path -> info.getMethodsCondition()
                        .getMethods().forEach(method -> served.add(method.name() + " " + path)));
            }
        });

        assertThat(served).isNotEmpty().allMatch(endpoint -> endpoint.contains(" /api/v1/"));
        assertThat(documented).isEqualTo(served);
        assertThat(JsonPath.<String>read(body, "$.info.title")).isEqualTo("Kheya API");
        assertThat(JsonPath.<String>read(body, "$.components.securitySchemes.apiKey.name")).isEqualTo("X-API-Key");
    }

    @Test
    void theDocument_needsAValidKey() throws Exception {
        mockMvc.perform(get("/api/v1/openapi").header("X-API-Key", "not-a-key")).andExpect(status().isUnauthorized());
    }
}
