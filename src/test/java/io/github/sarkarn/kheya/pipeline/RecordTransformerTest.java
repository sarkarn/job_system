package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.core.error.RecordRejectedException;
import io.github.sarkarn.kheya.definition.TransformDefinition;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecordTransformerTest {

    private static Map<String, Object> customer() {
        Map<String, Object> address = new LinkedHashMap<>();
        address.put("city", "Aarhus");
        address.put("country", "dk");
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", "42");
        record.put("name", "  Ada Lovelace ");
        record.put("email", " ADA@Example.com ");
        record.put("address", address);
        record.put("tags", List.of("vip", "beta"));
        record.put("active", "yes");
        record.put("balance", "12.50");
        record.put("updated_at", "2026-12-01T10:15:30Z");
        return record;
    }

    private static TransformDefinition mapping(Map<String, Object> mapping, List<String> required) {
        return new TransformDefinition(mapping, required, null, null);
    }

    @Test
    void mapsPathsAndAppliesTransformsInOrder() {
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("customer_id", Map.of("path", "id", "transform", "int"));
        mapping.put("full_name", Map.of("path", "name", "transform", "strip"));
        mapping.put("email", Map.of("path", "email", "transform", List.of("strip", "lower")));
        mapping.put("city", "address.city");
        mapping.put("country_code", Map.of("path", "address.country", "transform", "upper"));
        mapping.put("first_tag", "tags.0");
        mapping.put("tags", Map.of("path", "tags", "transform", "json"));
        mapping.put("active", Map.of("path", "active", "transform", "bool"));
        mapping.put("balance", Map.of("path", "balance", "transform", "decimal"));
        mapping.put("updated_at", Map.of("path", "updated_at", "transform", "timestamp"));

        Map<String, Object> row = new RecordTransformer(mapping(mapping, List.of()), null).apply(customer());

        assertThat(row).containsExactly(
                Map.entry("customer_id", 42L),
                Map.entry("full_name", "Ada Lovelace"),
                Map.entry("email", "ada@example.com"),
                Map.entry("city", "Aarhus"),
                Map.entry("country_code", "DK"),
                Map.entry("first_tag", "vip"),
                Map.entry("tags", "[\"vip\",\"beta\"]"),
                Map.entry("active", true),
                Map.entry("balance", new BigDecimal("12.50")),
                Map.entry("updated_at", OffsetDateTime.of(2026, 12, 1, 10, 15, 30, 0, ZoneOffset.UTC)));
    }

    @Test
    void defaultApplies_whenTheValueIsMissing_orTransformedToNothing() {
        Map<String, Object> mapping = Map.of(
                "status", Map.of("path", "status", "default", "unknown"),
                "nickname", Map.of("path", "nickname", "transform", "none_if_empty", "default", "n/a"));
        Map<String, Object> source = new LinkedHashMap<>(customer());
        source.put("nickname", "   ");

        Map<String, Object> row = new RecordTransformer(mapping(mapping, List.of()), null).apply(source);

        assertThat(row).containsEntry("status", "unknown").containsEntry("nickname", "n/a");
    }

    @Test
    void missingRequiredField_rejectsTheRecord_withItsKey() {
        Map<String, Object> mapping = Map.of("email", Map.of("path", "email", "transform", List.of("strip", "none_if_empty")));
        Map<String, Object> source = new LinkedHashMap<>(customer());
        source.put("email", "");

        RecordTransformer transformer = new RecordTransformer(mapping(mapping, List.of("email")), null);

        assertThatThrownBy(() -> transformer.apply(source))
                .isInstanceOf(RecordRejectedException.class)
                .hasMessageContaining("required field 'email'")
                .extracting(ex -> ((RecordRejectedException) ex).getRecordKey()).isEqualTo("42");
    }

    @Test
    void valueThatCannotBeConverted_rejectsTheRecord_namingTheColumn() {
        Map<String, Object> source = new LinkedHashMap<>(customer());
        source.put("id", "forty-two");
        RecordTransformer transformer = new RecordTransformer(
                mapping(Map.of("customer_id", Map.of("path", "id", "transform", "int")), List.of()), null);

        assertThatThrownBy(() -> transformer.apply(source))
                .isInstanceOf(RecordRejectedException.class)
                .hasMessageContaining("customer_id: cannot convert text (9 chars) to int")
                .hasMessageNotContaining("forty-two");
    }

    @Test
    void hookRunsAfterMapping_andCanSkipRecords() {
        RecordHook hook = (row, source) -> {
            if ("dk".equals(((Map<?, ?>) source.get("address")).get("country"))) {
                return null;
            }
            row.put("source", "hook");
            return row;
        };
        RecordTransformer transformer = new RecordTransformer(mapping(Map.of("city", "address.city"), List.of()), hook);

        assertThat(transformer.apply(customer())).isNull();

        Map<String, Object> swedish = new LinkedHashMap<>(customer());
        swedish.put("address", Map.of("city", "Lund", "country", "se"));
        assertThat(transformer.apply(swedish)).containsEntry("city", "Lund").containsEntry("source", "hook");
    }

    @Test
    void withoutMapping_recordsPassThrough() {
        Map<String, Object> row = new RecordTransformer(TransformDefinition.passThrough(), null).apply(customer());

        assertThat(row).isEqualTo(customer());
    }

    @Test
    void mistakesInTheMapping_failWhenBuilt() {
        assertThatThrownBy(() -> new RecordTransformer(mapping(Map.of("x", Map.of("path", "a", "transform", "uppercase")), List.of()), null))
                .hasMessageContaining("transform.mapping.x.transform: unknown transform 'uppercase'");
        assertThatThrownBy(() -> new RecordTransformer(mapping(Map.of("x", Map.of("pth", "a")), List.of()), null))
                .hasMessageContaining("transform.mapping.x: unknown key 'pth'");
        assertThatThrownBy(() -> new RecordTransformer(mapping(Map.of("x", 5), List.of()), null))
                .hasMessageContaining("transform.mapping.x: must be a source path");
        assertThatThrownBy(() -> new RecordTransformer(mapping(Map.of("x", "a"), List.of("y")), null))
                .hasMessageContaining("transform.required: 'y' is not in the mapping");
    }
}
