package com.nns.job.system.exec;

import com.nns.job.system.core.JobInstancePreExecuteCallback;

@lombok.extern.slf4j.Slf4j
public class TestJobInstancePreExecuteCallback implements JobInstancePreExecuteCallback {
    @Override
    public void beforeStart() {
        log.info("Performing pre-job work");
    }
}
