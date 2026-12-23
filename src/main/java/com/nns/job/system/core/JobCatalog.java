package com.nns.job.system.core;

import java.util.Collection;

/**
 * A source of jobs that are not Spring beans themselves, such as jobs defined in YAML.
 * JobRunner runs the jobs of every JobCatalog bean alongside the JobFactory beans.
 */
public interface JobCatalog {

    Collection<JobFactory> jobFactories();
}
