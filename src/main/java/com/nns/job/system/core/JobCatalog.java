package com.nns.job.system.core;

import java.util.Collection;

/**
 * A source of jobs that are not Spring beans themselves, such as jobs defined in YAML.
 * JobRunner runs the jobs of every JobCatalog bean alongside the JobFactory beans.
 */
public interface JobCatalog {

    Collection<JobFactory> jobFactories();

    /**
     * Builds the catalog's jobs again from their source, without using them yet. A catalog that
     * cannot reload returns its current jobs.
     *
     * @throws RuntimeException if the source is invalid; the catalog is unchanged
     */
    default Collection<JobFactory> load() {
        return jobFactories();
    }

    /** Starts using jobs returned by {@link #load()}. */
    default void replace(Collection<JobFactory> jobs) {
    }
}
