package io.github.sarkarn.kheya.examples;

import io.github.sarkarn.kheya.core.JobTaskInstancePostExecuteCallback;
import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import lombok.extern.slf4j.Slf4j;

/** Called after each task of the sample job: the place for per-task clean-up. */
@Slf4j
public class HelloTaskPostExecuteCallback implements JobTaskInstancePostExecuteCallback {

    @Override
    public void postJobTaskExecute(JobTaskInstance jobTaskInstance) {
        log.info("Task finished");
    }
}
