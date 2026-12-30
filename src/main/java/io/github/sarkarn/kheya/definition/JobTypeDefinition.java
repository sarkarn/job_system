package io.github.sarkarn.kheya.definition;

/**
 * A kind of job from job_types.json: a (source type, destination type) pair and the template its
 * jobs get by default.
 */
public record JobTypeDefinition(String source, String destination, String defaultTemplate, String description) {

    public JobTypeDefinition {
        if (source == null || destination == null) {
            throw new IllegalArgumentException("source and destination are required");
        }
    }
}
