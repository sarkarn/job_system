package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.connector.DestinationWriter;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.definition.ResolvedJob;

/** What a handler works with during one run of a pipeline job. */
public record PipelineContext(ResolvedJob job, SourceReader reader, DestinationWriter writer,
                              RecordTransformer transformer) {

    public int pageSize() {
        return job.definition().performance().pageSize();
    }
}
