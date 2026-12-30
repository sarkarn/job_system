package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobParametersTest {

    private final JobParameters parameters = new JobParameters(Map.of(
            "region", new ParameterDefinition("string", null, "EU", List.of("EU", "US"), "Where"),
            "asOf", new ParameterDefinition("date", true, null, null, null),
            "limit", new ParameterDefinition("int", null, 100, null, null),
            "rate", new ParameterDefinition("decimal", null, "1.50", null, null),
            "full", new ParameterDefinition("bool", null, false, null, null),
            "since", new ParameterDefinition("timestamp", null, "2026-01-01T00:00:00Z", null, null)));

    @Test
    void givenValuesAreChecked_andTheOthersTakeTheirDefault() {
        Map<String, Object> resolved = parameters.resolve(Map.of("region", "US", "asOf", "2026-01-31", "limit", "250",
                "full", true));

        assertThat(resolved).containsEntry("region", "US").containsEntry("asOf", "2026-01-31")
                .containsEntry("limit", 250L).containsEntry("rate", new BigDecimal("1.5"))
                .containsEntry("full", true).containsEntry("since", "2026-01-01T00:00:00Z");
        assertThat(parameters.required()).containsExactly("asOf");
    }

    @Test
    void aMissingUnknownOrWrongParameter_isRefused_byName_withoutItsValue() {
        assertThatThrownBy(() -> parameters.resolve(Map.of("region", "EU")))
                .isInstanceOf(InvalidRunRequestException.class).hasMessage("Parameter 'asOf' is required");
        assertThatThrownBy(() -> parameters.resolve(Map.of("asOf", "2026-01-31", "colour", "red")))
                .hasMessageStartingWith("Unknown parameter(s) [colour]");
        assertThatThrownBy(() -> parameters.resolve(Map.of("asOf", "2026-01-31", "region", "APAC-secret")))
                .hasMessage("Parameter region must be one of [EU, US]");
        assertThatThrownBy(() -> parameters.resolve(Map.of("asOf", "31/01/2026")))
                .hasMessage("Parameter asOf must be a date such as 2026-01-31, was text that is not one")
                .hasMessageNotContaining("31/01");
        assertThatThrownBy(() -> parameters.resolve(Map.of("asOf", "2026-01-31", "limit", 2.5)))
                .hasMessage("Parameter limit must be a whole number, was a number");
        assertThatThrownBy(() -> JobParameters.NONE.resolve(Map.of("x", 1)))
                .hasMessageStartingWith("This job takes no parameters");
        assertThat(JobParameters.NONE.resolve(null)).isNull();
    }

    @Test
    void aDeclaration_isEitherRequiredOrHasADefault_andItsDefaultMustBeAllowed() {
        assertThatThrownBy(() -> new ParameterDefinition("string", true, "EU", null, null))
                .hasMessage("a required parameter has no default");
        assertThatThrownBy(() -> new ParameterDefinition("string", false, null, null, null))
                .hasMessage("needs \"required\": true or a default");
        assertThatThrownBy(() -> new ParameterDefinition("text", true, null, null, null))
                .hasMessageStartingWith("type must be one of");
        assertThatThrownBy(() -> new ParameterDefinition("string", null, "APAC", List.of("EU"), null))
                .hasMessage("default is not one of the allowed values");
        assertThatThrownBy(() -> new JobParameters(Map.of("1st", new ParameterDefinition("int", true, null, null, null))))
                .hasMessageStartingWith("parameters: '1st' is not a valid name");
    }

    @Test
    void aChainTarget_passesTheEndingRunsParameters() {
        ChainTarget target = ChainTarget.parse(Map.of("job", "load_marts",
                "parameters", Map.of("region", "{{param.region}}", "label", "marts-{{param.region}}-{{param.limit}}",
                        "fixed", 7)));

        assertThat(target.referencedParameters()).containsExactly("limit", "region");
        assertThat(target.parametersFor(Map.of("region", "US", "limit", 250L)))
                .containsEntry("region", "US").containsEntry("label", "marts-US-250").containsEntry("fixed", 7);
        assertThat(ChainTarget.parse("plain")).isEqualTo(new ChainTarget("plain", Map.of()));
        assertThatThrownBy(() -> ChainTarget.list("onSuccess", List.of(Map.of("jobs", "x"))))
                .hasMessageStartingWith("onSuccess has unknown field(s) [jobs]");
        assertThatThrownBy(() -> ChainTarget.list("onSuccess", List.of("a", Map.of("job", "a"))))
                .hasMessage("onSuccess names job 'a' twice");
    }
}
