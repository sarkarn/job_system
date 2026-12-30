package io.github.sarkarn.kheya.definition;

import io.github.sarkarn.kheya.core.JobParameters;
import io.github.sarkarn.kheya.core.JobSchedule;
import io.github.sarkarn.kheya.core.ParameterDefinition;

import java.util.LinkedHashMap;
import java.util.Map;

/** Checks of the fields that pipeline and Java job files share: parameters and their schedule. */
final class RunFields {

    private RunFields() {
    }

    /** The job's declared parameters, each checked; errors name the parameter. */
    static JobParameters parameters(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return JobParameters.NONE;
        }
        Map<String, ParameterDefinition> declared = new LinkedHashMap<>();
        raw.forEach((name, definition) -> {
            if (!(definition instanceof Map)) {
                throw new IllegalArgumentException("parameters." + name + " must be an object");
            }
            try {
                declared.put(name, ConfigMapper.convert(definition, ParameterDefinition.class));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("parameters." + name + ": " + ex.getMessage());
            }
        });
        return new JobParameters(declared);
    }

    /** A schedule starts runs with the default parameters, so a job with a required one has none. */
    static void check(JobSchedule schedule, JobParameters parameters) {
        if (schedule != null && !parameters.required().isEmpty()) {
            throw new IllegalArgumentException("a job with required parameters " + parameters.required()
                    + " cannot have a schedule: scheduled runs use the defaults");
        }
    }
}
