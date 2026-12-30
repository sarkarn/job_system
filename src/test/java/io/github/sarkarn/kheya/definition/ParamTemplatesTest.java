package io.github.sarkarn.kheya.definition;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParamTemplatesTest {

    @Test
    void placeholdersAreReplaced_inNestedOptions_keepingTheTypeOfAWholeValue() {
        Map<String, Object> options = Map.of("path", "/regions/{{param.region}}/orders",
                "params", Map.of("limit", "{{param.limit}}", "tags", List.of("a-{{param.region}}")),
                "body", Map.of("full", "{{param.full}}"));

        Map<String, Object> applied = ParamTemplates.apply(options, Map.of("region", "EU", "limit", 50L, "full", true));

        assertThat(applied).containsEntry("path", "/regions/EU/orders")
                .containsEntry("params", Map.of("limit", 50L, "tags", List.of("a-EU")))
                .containsEntry("body", Map.of("full", true));
        assertThat(ParamTemplates.used(options)).isTrue();
        assertThat(ParamTemplates.used(Map.of("path", "/orders", "params", Map.of("since", "{{watermark}}")))).isFalse();
    }

    @Test
    void placeholdersAreAllowed_onlyInRestAndFileOptionsThatCannotChangeSql() {
        assertThatCode(() -> ParamTemplates.check("source", "rest_api",
                Map.of("path", "/{{param.region}}", "headers", Map.of("X-Region", "{{param.region}}")), Set.of("region")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> ParamTemplates.check("source", "rest_api", Map.of("recordsPath", "{{param.region}}"),
                Set.of("region")))
                .hasMessageStartingWith("source.recordsPath: {{param.x}} is not allowed here");
        assertThatThrownBy(() -> ParamTemplates.check("destination", "postgres", Map.of("table", "t_{{param.region}}"),
                Set.of("region")))
                .hasMessage("destination.table: {{param.x}} is not allowed here (a postgres connection takes none)");
        assertThatThrownBy(() -> ParamTemplates.check("source", "file", Map.of("path", "in/{{param.day}}/*.csv"),
                Set.of("region")))
                .hasMessage("source.path: {{param.x}} names undeclared parameter(s) [day]");
    }

    @Test
    void aValueInAPath_cannotChangeWhereTheJobReadsOrWrites() {
        Map<String, Object> rest = Map.of("path", "/regions/{{param.region}}/orders", "params", Map.of("q", "{{param.region}}"));
        assertThat(ParamTemplates.apply("rest_api", rest, Map.of("region", "../admin?x=1 2")))
                .containsEntry("path", "/regions/..%2Fadmin%3Fx=1%202/orders")
                .containsEntry("params", Map.of("q", "../admin?x=1 2")); // the client encodes query values
        assertThat(ParamTemplates.apply("rest_api", Map.of("path", "{{param.id}}"), Map.of("id", 7L)))
                .containsEntry("path", "7");

        Map<String, Object> file = Map.of("path", "orders_{{param.day}}.csv");
        assertThat(ParamTemplates.apply("file", file, Map.of("day", "2026-01-31")))
                .containsEntry("path", "orders_2026-01-31.csv");
        for (String bad : List.of("*", "../x", "a/b", "a\\b", "[a]")) {
            assertThatThrownBy(() -> ParamTemplates.apply("file", file, Map.of("day", bad)))
                    .hasMessage("Parameter 'day' cannot go into a file path: its value holds a path separator, '..'"
                            + " or a glob character (* ? [ ] { })");
        }
    }
}
