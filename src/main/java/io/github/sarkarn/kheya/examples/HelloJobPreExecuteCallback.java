package io.github.sarkarn.kheya.examples;

import io.github.sarkarn.kheya.core.JobInstancePreExecuteCallback;
import lombok.extern.slf4j.Slf4j;

/** Called once before the sample job's tasks start: the place for work the tasks share. */
@Slf4j
public class HelloJobPreExecuteCallback implements JobInstancePreExecuteCallback {

    @Override
    public void beforeStart() {
        log.info("Getting ready");
    }
}
