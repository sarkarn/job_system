package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.core.JobSchedule;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DefinitionMaskerTest {

    @Test
    @SuppressWarnings("unchecked")
    void credentialsAreMasked_secretReferencesAndOrdinarySettingsAreKept() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("connectionRef", "crm");
        source.put("path", "/v1/contacts?page=1&access_token=tok42&apiKey=k99");
        source.put("headers", Map.of("X-Tenant", "acme", "X-Api-Key", "abc123"));
        source.put("params", Map.of("api_key", "abc123", "since", "{{watermark}}", "page", 1));
        source.put("auth", Map.of("type", "oauth2", "tokenUrl", "https://login/token", "clientId", "app",
                "clientSecret", "s3cret", "extra", "hidden"));
        source.put("password", Map.of("secret", "crm-password"));
        source.put("url", "jdbc:postgresql://loader:hunter2@db:5432/crm");
        source.put("items", List.of(Map.of("token", "t0ken", "name", "a")));
        JobDefinition definition = new JobDefinition("masked", "A job", true, null, null,
                EndpointDefinition.fromMap(source), EndpointDefinition.fromMap(Map.of("connectionRef", "dw", "table", "t")),
                null, null, null, null, null, null, new JobSchedule("0 0 * * * *", List.of("dev")), null);

        Map<String, Object> masked = DefinitionMasker.mask(definition);
        Map<String, Object> src = (Map<String, Object>) masked.get("source");

        assertThat(src).containsEntry("connectionRef", "crm")
                .containsEntry("path", "/v1/contacts?page=1&access_token=" + DefinitionMasker.MASK + "&apiKey=" + DefinitionMasker.MASK);
        assertThat((Map<String, Object>) src.get("headers"))
                .containsEntry("X-Tenant", DefinitionMasker.MASK).containsEntry("X-Api-Key", DefinitionMasker.MASK);
        assertThat((Map<String, Object>) src.get("params")).containsEntry("api_key", DefinitionMasker.MASK)
                .containsEntry("since", "{{watermark}}").containsEntry("page", 1);
        assertThat((Map<String, Object>) src.get("auth")).containsEntry("type", "oauth2")
                .containsEntry("tokenUrl", "https://login/token").containsEntry("clientId", "app")
                .containsEntry("clientSecret", DefinitionMasker.MASK).containsEntry("extra", DefinitionMasker.MASK);
        assertThat(src).containsEntry("password", Map.of("secret", "crm-password"))
                .containsEntry("url", "jdbc:postgresql://loader:" + DefinitionMasker.MASK + "@db:5432/crm");
        assertThat((List<Map<String, Object>>) src.get("items")).singleElement()
                .satisfies(item -> assertThat(item).containsEntry("token", DefinitionMasker.MASK).containsEntry("name", "a"));
        assertThat(masked).containsEntry("jobName", "masked").containsKey("schedule");
        assertThat(masked.toString()).doesNotContain("abc123", "s3cret", "hunter2", "t0ken", "hidden", "tok42", "k99");
    }
}
