package com.nns.job.system.pipeline;

import com.nns.job.system.connector.DestinationWriter;
import com.nns.job.system.connector.SourceReader;
import com.nns.job.system.definition.ResolvedJob;

/** What a handler works with during one run of a pipeline job. */
public record PipelineContext(ResolvedJob job, SourceReader reader, DestinationWriter writer,
                              RecordTransformer transformer) {

    public int pageSize() {
        return job.definition().performance().pageSize();
    }
}
