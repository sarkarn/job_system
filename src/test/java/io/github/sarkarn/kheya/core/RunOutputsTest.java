package io.github.sarkarn.kheya.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunOutputsTest {

    @Test
    void scalarOutputs_areKeptInOrder_andReadBackFromJson() {
        RunOutputs outputs = new RunOutputs();
        outputs.put("rowCount", 42L);
        outputs.put("asOf", "2026-12-29");
        outputs.put("complete", true);
        outputs.put("rowCount", 43L);

        assertThat(outputs.values()).containsExactly(Map.entry("rowCount", 43L), Map.entry("asOf", "2026-12-29"),
                Map.entry("complete", true));
        assertThat(RunOutputs.read(outputs.toJson())).containsEntry("rowCount", 43).containsEntry("complete", true);
        assertThat(new RunOutputs().toJson()).as("none stored").isNull();
        assertThat(RunOutputs.read(null)).isEmpty();
    }

    @Test
    void badKeysValuesAndSizes_areRefused_withoutQuotingTheValue() {
        RunOutputs outputs = new RunOutputs();
        assertThatThrownBy(() -> outputs.put("row count", 1)).hasMessageContaining("is not a name");
        assertThatThrownBy(() -> outputs.put("rows", List.of(1, 2))).hasMessageContaining("string, number or boolean");
        assertThatThrownBy(() -> outputs.put("rows", null)).hasMessageContaining("was null");

        String big = "s3cret".repeat(1000);
        assertThatThrownBy(() -> outputs.put("big", big))
                .hasMessageContaining("at most 4096 bytes").hasMessageNotContaining("s3cret");
        assertThat(outputs.values()).as("the refused value is not kept").isEmpty();

        for (int i = 0; i < RunOutputs.MAX_KEYS; i++) {
            outputs.put("k" + i, i);
        }
        outputs.put("k0", 99); // replacing is fine
        assertThatThrownBy(() -> outputs.put("oneMore", 1)).hasMessageContaining("at most 50 outputs");
    }

    @Test
    void chains_passUpstreamOutputs_alongsideParameters() {
        ChainTarget target = new ChainTarget("load_marts", Map.of(
                "rows", "{{upstream.rowCount}}",
                "label", "{{param.region}}-{{upstream.asOf}}",
                "missing", "{{upstream.nothing}}"));

        Map<String, Object> passed = target.parametersFor(Map.of("region", "EU"),
                Map.of("rowCount", 42L, "asOf", "2026-12-29"));

        assertThat(passed).containsEntry("rows", 42L).containsEntry("label", "EU-2026-12-29");
        assertThat(passed.get("missing")).isNull();
        assertThat(target.referencedParameters()).as("only {{param.x}} must be declared").containsExactly("region");
    }
}
