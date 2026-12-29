package com.nns.job.system.exec;

import com.nns.job.system.core.JobTaskInstancePostExecuteCallback;
import com.nns.job.system.db.entity.JobTaskInstance;

@lombok.extern.slf4j.Slf4j
public class TestJobTaskInstancePostExecuteCallback implements JobTaskInstancePostExecuteCallback {

    @Override
    public void postJobTaskExecute(JobTaskInstance jobTaskInstance) {
        log.info("Performing post task execution work");
    }
}
