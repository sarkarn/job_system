package com.nns.job.system.definition;

import com.nns.job.system.connector.DestinationBinding;
import com.nns.job.system.connector.SourceBinding;

/**
 * A pipeline job ready to run: its merged definition, its job type, and its source and
 * destination bound to connectors with their options checked.
 *
 * @param file the definition file the job came from, for messages
 */
public record ResolvedJob(JobDefinition definition, String jobType, String file,
                          SourceBinding<?> source, DestinationBinding<?> destination) {

    public String jobName() {
        return definition.jobName();
    }
}
